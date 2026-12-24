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

package google.registry.tools;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Strings.isNullOrEmpty;
import static google.registry.util.PreconditionsUtils.checkArgumentPresent;
import static google.registry.util.X509Utils.extractHostnames;
import static google.registry.util.X509Utils.formatHostnamesHeader;
import static google.registry.util.X509Utils.getCertificateHash;
import static google.registry.util.X509Utils.loadCertificateChain;
import static google.registry.util.X509Utils.sanitizeForLog;
import static google.registry.util.X509Utils.validateCertificateChain;

import com.beust.jcommander.Parameter;
import com.beust.jcommander.Parameters;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.flogger.FluentLogger;
import com.google.common.net.InetAddresses;
import google.registry.flows.TlsCredentials;
import google.registry.flows.certs.CertificateChecker;
import google.registry.model.registrar.Registrar;
import google.registry.tools.params.PathParameter;
import google.registry.util.Clock;
import google.registry.util.X509Utils;
import google.registry.util.X509Utils.CertificateChainValidationResult;
import jakarta.inject.Inject;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.Optional;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import javax.net.ssl.X509TrustManager;

/** A command to test registrar login credentials. */
@Parameters(separators = " =", commandDescription = "Test registrar login credentials")
final class ValidateLoginCredentialsCommand implements Command {

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();
  private static final int MAX_LOGGED_FAILURE_REASON_LENGTH = 512;

  @Parameter(
      names = {"-c", "--client"},
      description = "Client identifier of the registrar to test",
      required = true)
  private String clientId;

  @Parameter(
      names = {"-p", "--password"},
      description = "Password of the registrar to test",
      required = true)
  private String password;

  @Nullable
  @Parameter(
      names = {"-f", "--cert_file"},
      description =
          "File containing the client certificate (or PEM certificate chain with leaf first,"
              + " required for hostname-based auth)",
      validateWith = PathParameter.InputFile.class)
  private Path clientCertificatePath;

  @Nullable
  @Parameter(
      names = {"-h", "--cert_hash"},
      description =
          "Hash of the client certificate (supports pinned fingerprint auth only; use --cert_file"
              + " for hostname-based auth).")
  private String clientCertificateHash;

  @Nullable
  @Parameter(
      names = {"-i", "--ip_address"},
      description = "Client ip address to pretend to use")
  private String clientIpAddress = "10.0.0.1";

  @Inject CertificateChecker certificateChecker;
  @Inject Clock clock;

  @VisibleForTesting
  Supplier<X509TrustManager> trustManagerSupplier = X509Utils::getDefaultTrustManager;

  @Override
  public void run() throws Exception {
    checkArgument(
        clientCertificatePath == null || isNullOrEmpty(clientCertificateHash),
        "Can't specify both --cert_hash and --cert_file");
    String certHash = clientCertificateHash;
    boolean chainValidated = false;
    ImmutableSet<String> hostnames = ImmutableSet.of();
    if (clientCertificatePath != null) {
      ImmutableList<X509Certificate> certChain = loadCertificateChain(clientCertificatePath);
      X509Certificate leafCert = certChain.getFirst();
      certHash = getCertificateHash(leafCert);
      CertificateChainValidationResult validationResult =
          validateCertificateChain(
              certChain.toArray(new X509Certificate[0]), trustManagerSupplier.get());
      chainValidated = validationResult.valid();
      if (chainValidated) {
        hostnames =
            formatHostnamesHeader(extractHostnames(leafCert), certHash)
                .map(X509Utils::parseHostnamesHeader)
                .orElseGet(ImmutableSet::of);
      } else {
        logger.atInfo().log(
            "Client certificate chain validation failed: %s",
            sanitizeForLog(
                validationResult.failureReason().orElse("unknown"),
                MAX_LOGGED_FAILURE_REASON_LENGTH));
      }
    }
    Registrar registrar =
        checkArgumentPresent(
            Registrar.loadByRegistrarId(clientId), "Registrar %s not found", clientId);
    new TlsCredentials(
            true,
            Optional.ofNullable(certHash),
            chainValidated,
            hostnames,
            Optional.ofNullable(InetAddresses.forString(clientIpAddress)),
            certificateChecker,
            clock)
        .validate(registrar, password);
    checkState(
        registrar.isLive(), "Registrar %s has non-live state: %s", clientId, registrar.getState());
  }
}
