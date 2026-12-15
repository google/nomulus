// Copyright 2026 The Nomulus Authors. All Rights Reserved.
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

import static com.google.common.truth.Truth.assertThat;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import google.registry.model.eppcommon.Trid;
import google.registry.model.eppoutput.EppOutput;
import google.registry.model.eppoutput.EppResponse;
import google.registry.model.eppoutput.Greeting;
import google.registry.model.eppoutput.Result.Code;
import google.registry.testing.FakeResponse;
import google.registry.util.ProxyHttpHeaders;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Unit tests for {@link EppRequestHandler}. */
class EppRequestHandlerTest {

  private static final byte[] INPUT_XML = "<epp/>".getBytes(UTF_8);

  private FakeResponse executeWithOutput(EppOutput output) {
    EppController eppController = mock(EppController.class);
    SessionMetadata sessionMetadata = mock(SessionMetadata.class);
    TransportCredentials credentials = mock(TransportCredentials.class);
    FakeResponse response = new FakeResponse();
    when(eppController.handleEppCommand(
            sessionMetadata, credentials, EppRequestSource.TLS, false, false, INPUT_XML))
        .thenReturn(output);

    EppRequestHandler handler = new EppRequestHandler();
    handler.eppController = eppController;
    handler.response = response;
    handler.executeEpp(sessionMetadata, credentials, EppRequestSource.TLS, false, false, INPUT_XML);

    verify(sessionMetadata).save(response);
    assertThat(response.getStatus()).isEqualTo(SC_OK);
    return response;
  }

  private static EppOutput responseWithCode(Code code) {
    return EppOutput.create(
        new EppResponse.Builder()
            .setResultFromCode(code)
            .setTrid(Trid.create("ABC-12345", "SRV-67890"))
            .build());
  }

  @ParameterizedTest
  @EnumSource(
      value = Code.class,
      names = {
        "SUCCESS_AND_CLOSE",
        "AUTHENTICATION_ERROR_CLOSING_CONNECTION",
        "SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION",
      })
  void testExecuteEpp_setsCloseHeaderForSessionClosingCodes(Code code) {
    FakeResponse response = executeWithOutput(responseWithCode(code));
    assertThat(response.getHeaders()).containsEntry(ProxyHttpHeaders.EPP_SESSION, "close");
  }

  @ParameterizedTest
  @EnumSource(
      value = Code.class,
      names = {"SUCCESS", "COMMAND_USE_ERROR", "COMMAND_FAILED"})
  void testExecuteEpp_omitsCloseHeaderForNonClosingCodes(Code code) {
    FakeResponse response = executeWithOutput(responseWithCode(code));
    assertThat(response.getHeaders()).doesNotContainKey(ProxyHttpHeaders.EPP_SESSION);
  }

  @Test
  void testExecuteEpp_omitsCloseHeaderForGreeting() {
    EppOutput greeting =
        EppOutput.create(
            Greeting.create(Instant.parse("2026-01-01T00:00:00Z"), "Example EPP Server"));
    FakeResponse response = executeWithOutput(greeting);
    assertThat(response.getHeaders()).doesNotContainKey(ProxyHttpHeaders.EPP_SESSION);
  }
}
