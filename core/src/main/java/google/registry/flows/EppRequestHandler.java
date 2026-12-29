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

package google.registry.flows;

import static google.registry.flows.FlowUtils.marshalWithLenientRetry;
import static google.registry.model.eppoutput.Result.Code.SUCCESS_AND_CLOSE;
import static google.registry.xml.XmlTransformer.prettyPrint;
import static jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.flogger.FluentLogger;
import com.google.common.net.MediaType;
import google.registry.model.eppoutput.EppOutput;
import google.registry.request.Response;
import google.registry.util.ProxyHttpHeaders;
import google.registry.util.StopwatchLogger;
import jakarta.inject.Inject;
import javax.annotation.Nullable;

/** Handle an EPP request and response. */
public class EppRequestHandler {

  private static final MediaType APPLICATION_EPP_XML =
      MediaType.create("application", "epp+xml").withCharset(UTF_8);

  private static final FluentLogger logger = FluentLogger.forEnclosingClass();

  @Inject EppController eppController;
  @Inject Response response;

  @Inject
  EppRequestHandler() {}

  /** Handle an EPP request and write out a servlet response. */
  public void executeEpp(
      SessionMetadata sessionMetadata,
      TransportCredentials credentials,
      EppRequestSource eppRequestSource,
      boolean isDryRun,
      boolean isSuperuser,
      byte[] inputXmlBytes) {
    executeEpp(
        sessionMetadata,
        credentials,
        eppRequestSource,
        isDryRun,
        isSuperuser,
        inputXmlBytes,
        /* actorEmail= */ null);
  }

  /** Handle an EPP request with optional actor attribution and write out a servlet response. */
  public void executeEpp(
      SessionMetadata sessionMetadata,
      TransportCredentials credentials,
      EppRequestSource eppRequestSource,
      boolean isDryRun,
      boolean isSuperuser,
      byte[] inputXmlBytes,
      @Nullable String actorEmail) {
    try {
      EppOutput eppOutput =
          eppController.handleEppCommand(
              sessionMetadata,
              credentials,
              eppRequestSource,
              isDryRun,
              isSuperuser,
              inputXmlBytes,
              actorEmail);
      response.setContentType(APPLICATION_EPP_XML);
      final StopwatchLogger stopwatch = new StopwatchLogger();
      byte[] eppResponseXmlBytes = marshalWithLenientRetry(eppOutput);
      stopwatch.tick("Completed EPP output marshaling.");

      response.setPayload(new String(eppResponseXmlBytes, UTF_8));
      logger.atInfo().log(
          "EPP response: %s", prettyPrint(EppXmlSanitizer.sanitizeEppXml(eppResponseXmlBytes)));
      // Note that we always return 200 (OK) even if the EppController returns an error response.
      // This is because returning a non-OK HTTP status code will cause the proxy server to
      // silently close the connection without returning any data. The only time we will ever return
      // a non-OK status (400) is if we fail to muster even an EPP error response message. In that
      // case it's better to close the connection than to return garbage.
      response.setStatus(SC_OK);
      // Per RFC 5734, a server receiving a logout command must end the EPP session and close the
      // TCP connection. Since the app itself only gets HttpServletRequest and is not aware of TCP
      // sessions, it simply sets the HTTP response header to indicate the connection should be
      // closed by the proxy. Whether the EPP proxy actually terminates the connection with the
      // client is up to its implementation.
      // See: https://tools.ietf.org/html/rfc5734#section-2
      String authRegistrarId = null;
      try {
        authRegistrarId = sessionMetadata.getRegistrarId();
      } catch (IllegalStateException e) {
        // Session was invalidated (e.g. during logout)
      }
      if (authRegistrarId != null) {
        response.setHeader(ProxyHttpHeaders.LOGGED_IN_REGISTRAR, authRegistrarId);
      }
      if (eppOutput.isResponse()
          && eppOutput.getResponse().getResult().getCode() == SUCCESS_AND_CLOSE) {
        response.setHeader(ProxyHttpHeaders.EPP_SESSION, "close");
      }
    } catch (Exception e) {
      logger.atWarning().withCause(e).log("handleEppCommand general exception.");
      response.setStatus(SC_BAD_REQUEST);
    } finally {
      sessionMetadata.save(response);
    }
  }
}
