// Copyright 2017 The Nomulus Authors. All Rights Reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package google.registry.flows.session;

import static com.google.common.collect.Sets.difference;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.util.CollectionUtils.nullToEmpty;

import com.google.common.collect.ImmutableSet;
import com.google.common.flogger.FluentLogger;
import google.registry.flows.EppException;
import google.registry.flows.EppException.AuthenticationErrorClosingConnectionException;
import google.registry.flows.EppException.AuthenticationErrorException;
import google.registry.flows.EppException.AuthorizationErrorException;
import google.registry.flows.EppException.CommandUseErrorException;
import google.registry.flows.EppException.ParameterValuePolicyErrorException;
import google.registry.flows.EppException.UnimplementedExtensionException;
import google.registry.flows.EppException.UnimplementedObjectServiceException;
import google.registry.flows.EppException.UnimplementedProtocolVersionException;
import google.registry.flows.ExtensionManager;
import google.registry.flows.FlowModule.RegistrarId;
import google.registry.flows.FlowUtils.GenericXmlSyntaxErrorException;
import google.registry.flows.MutatingFlow;
import google.registry.flows.SessionMetadata;
import google.registry.flows.TlsCredentials;
import google.registry.flows.TlsCredentials.BadRegistrarCertificateException;
import google.registry.flows.TlsCredentials.BadRegistrarIpAddressException;
import google.registry.flows.TlsCredentials.MissingRegistrarCertificateException;
import google.registry.flows.TlsCredentials.RegistrarCertificateHostnameMismatchException;
import google.registry.flows.TlsCredentials.RevokedRegistrarCertificateException;
import google.registry.flows.TlsCredentials.UntrustedRegistrarCertificateException;
import google.registry.flows.TransportCredentials;
import google.registry.flows.TransportCredentials.BadRegistrarPasswordException;
import google.registry.model.eppcommon.ProtocolDefinition;
import google.registry.model.eppcommon.ProtocolDefinition.ServiceExtension;
import google.registry.model.eppinput.EppInput;
import google.registry.model.eppinput.EppInput.Login;
import google.registry.model.eppinput.EppInput.Options;
import google.registry.model.eppinput.EppInput.Services;
import google.registry.model.eppoutput.EppResponse;
import google.registry.model.registrar.Registrar;
import google.registry.monitoring.whitebox.EppMetric.CertificateAuthMechanism;
import google.registry.util.PasswordUtils.HashAlgorithm;
import google.registry.util.StopwatchLogger;
import jakarta.inject.Inject;
import java.util.Optional;
import java.util.Set;

/**
 * An EPP flow for login.
 *
 * @error {@link UnimplementedExtensionException}
 * @error {@link UnimplementedObjectServiceException}
 * @error {@link UnimplementedProtocolVersionException}
 * @error {@link GenericXmlSyntaxErrorException}
 * @error {@link BadRegistrarCertificateException}
 * @error {@link BadRegistrarIpAddressException}
 * @error {@link MissingRegistrarCertificateException}
 * @error {@link RevokedRegistrarCertificateException}
 * @error {@link UntrustedRegistrarCertificateException}
 * @error {@link RegistrarCertificateHostnameMismatchException}
 * @error {@link BadRegistrarPasswordException}
 * @error {@link LoginFlow.AlreadyLoggedInException}
 * @error {@link BadRegistrarIdException}
 * @error {@link LoginFlow.TooManyFailedLoginsException}
 * @error {@link LoginFlow.RegistrarAccountNotActiveException}
 * @error {@link LoginFlow.UnsupportedLanguageException}
 */
public class LoginFlow implements MutatingFlow {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  /** Maximum number of failed login attempts allowed per connection. */
  private static final int MAX_FAILED_LOGIN_ATTEMPTS_PER_CONNECTION = 3;

  @Inject ExtensionManager extensionManager;
  @Inject EppInput eppInput;
  @Inject SessionMetadata sessionMetadata;
  @Inject TransportCredentials credentials;
  @Inject @RegistrarId String registrarId;
  @Inject EppResponse.Builder responseBuilder;

  private Optional<CertificateAuthMechanism> certAuthMechanism = Optional.empty();

  @Inject LoginFlow() {}

  /**
   * Returns the client certificate authentication mechanism used once this login flow succeeds, or
   * empty if certificate authentication was not used or the login did not succeed.
   */
  public Optional<CertificateAuthMechanism> getCertAuthMechanism() {
    return certAuthMechanism;
  }

  /** Run the flow and log errors. */
  @Override
  public final EppResponse run() throws EppException {
    try {
      return runWithoutLogging();
    } catch (EppException e) {
      logger.atWarning().log("Login failed: %s", e.getMessage());
      throw e;
    }
  }

  /** Run the flow without bothering to log errors. The {@link #run} method will do that for us. */
  private EppResponse runWithoutLogging() throws EppException {
    final StopwatchLogger stopwatch = new StopwatchLogger();
    extensionManager.validate();  // There are no legal extensions for this flow.
    stopwatch.tick("LoginFlow extension validate");
    Login login = (Login) eppInput.getCommandWrapper().getCommand();
    stopwatch.tick("LoginFlow getCommand");
    if (!registrarId.isEmpty()) {
      throw new AlreadyLoggedInException();
    }
    Options options = login.getOptions();
    stopwatch.tick("LoginFlow getOptions");
    if (!ProtocolDefinition.LANGUAGE.equals(options.getLanguage())) {
      throw new UnsupportedLanguageException();
    }
    Services services = login.getServices();
    stopwatch.tick("LoginFlow getServices");

    Set<String> unsupportedObjectServices =
        difference(
            nullToEmpty(services.getObjectServices()),
            ProtocolDefinition.SUPPORTED_OBJECT_SERVICES);
    stopwatch.tick("LoginFlow difference unsupportedObjectServices");
    if (!unsupportedObjectServices.isEmpty()) {
      throw new UnimplementedObjectServiceException();
    }
    ImmutableSet.Builder<String> serviceExtensionUrisBuilder = new ImmutableSet.Builder<>();
    for (String uri : nullToEmpty(services.getServiceExtensions())) {
      ServiceExtension serviceExtension = ProtocolDefinition.getServiceExtensionFromUri(uri);
      if (serviceExtension == null) {
        throw new UnimplementedExtensionException();
      }
      serviceExtensionUrisBuilder.add(uri);
    }
    stopwatch.tick("LoginFlow serviceExtensionUrisBuilder");
    Optional<Registrar> registrar = Registrar.loadByRegistrarIdCached(login.getClientId());
    if (registrar.isEmpty()) {
      throw new BadRegistrarIdException(login.getClientId());
    }
    stopwatch.tick("LoginFlow loadByRegistrarIdCached");
    // AuthenticationErrorExceptions will propagate up through here.
    HashAlgorithm hashAlgorithm;
    Optional<CertificateAuthMechanism> validatedAuthMechanism = Optional.empty();
    try {
      // Extract the certificate auth mechanism only for TlsCredentials so the transport-agnostic
      // TransportCredentials.validate(...) interface stays decoupled from TLS details.
      if (credentials instanceof TlsCredentials tlsCredentials) {
        TlsCredentials.ValidationResult validationResult =
            tlsCredentials.validateWithResult(registrar.get(), login.getPassword());
        hashAlgorithm = validationResult.hashAlgorithm();
        validatedAuthMechanism = validationResult.certAuthMechanism();
      } else {
        hashAlgorithm = credentials.validate(registrar.get(), login.getPassword());
      }
    } catch (AuthenticationErrorException e) {
      sessionMetadata.incrementFailedLoginAttempts();
      if (sessionMetadata.getFailedLoginAttempts() > MAX_FAILED_LOGIN_ATTEMPTS_PER_CONNECTION) {
        throw new TooManyFailedLoginsException();
      } else {
        throw e;
      }
    }
    stopwatch.tick("LoginFlow credentials.validate");
    if (!registrar.get().isLive()) {
      throw new RegistrarAccountNotActiveException();
    }

    // TODO(b/458423787): Remove this circa March 2026 after enough time has passed for the logins
    // to have transitioned to Argon2 hashing.
    if (login.getNewPassword().isPresent() || hashAlgorithm != HashAlgorithm.ARGON_2_ID) {
      String newPassword =
          login
              .getNewPassword()
              .orElseGet(
                  () -> {
                    logger.atInfo().log("Rehashing existing registrar password with ARGON_2_ID");
                    return login.getPassword();
                  });
      // Load fresh from database (bypassing the cache) to ensure we don't save stale data.
      Optional<Registrar> freshRegistrar = Registrar.loadByRegistrarId(login.getClientId());
      stopwatch.tick("LoginFlow reload freshRegistrar");
      if (freshRegistrar.isEmpty()) {
        throw new BadRegistrarIdException(login.getClientId());
      }
      tm().put(freshRegistrar.get().asBuilder().setPassword(newPassword).build());
      stopwatch.tick("LoginFlow updated password");
    }

    // We are in!
    this.certAuthMechanism = validatedAuthMechanism;
    sessionMetadata.resetFailedLoginAttempts();
    stopwatch.tick("LoginFlow resetFailedLoginAttempts");
    sessionMetadata.setRegistrarId(login.getClientId());
    stopwatch.tick("LoginFlow setRegistrarId");
    sessionMetadata.setServiceExtensionUris(serviceExtensionUrisBuilder.build());
    stopwatch.tick("LoginFlow setServiceExtensionUris");
    EppResponse eppResponse = responseBuilder.setIsLoginResponse().build();
    stopwatch.tick("LoginFlow eppResponse build()");
    return eppResponse;
  }

  /** Registrar with this ID could not be found. */
  static class BadRegistrarIdException extends AuthenticationErrorException {
    BadRegistrarIdException(String registrarId) {
      super("Registrar with this ID could not be found: " + registrarId);
    }
  }

  /** Registrar login failed too many times. */
  static class TooManyFailedLoginsException extends AuthenticationErrorClosingConnectionException {
    TooManyFailedLoginsException() {
      super("Registrar login failed too many times");
    }
  }

  /** Registrar account is not active. */
  static class RegistrarAccountNotActiveException extends AuthorizationErrorException {
    RegistrarAccountNotActiveException() {
      super("Registrar account is not active");
    }
  }

  /** Registrar is already logged in. */
  static class AlreadyLoggedInException extends CommandUseErrorException {
    AlreadyLoggedInException() {
      super("Registrar is already logged in");
    }
  }

  /** Specified language is not supported. */
  static class UnsupportedLanguageException extends ParameterValuePolicyErrorException {
    UnsupportedLanguageException() {
      super("Specified language is not supported");
    }
  }
}
