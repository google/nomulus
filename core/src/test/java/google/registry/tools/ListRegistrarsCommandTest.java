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

import static google.registry.request.JsonResponse.JSON_SAFETY_PREFIX;
import static google.registry.tools.server.ListObjectsAction.FIELDS_PARAM;
import static google.registry.tools.server.ListObjectsAction.FULL_FIELD_NAMES_PARAM;
import static google.registry.tools.server.ListObjectsAction.PRINT_HEADER_ROW_PARAM;
import static google.registry.tools.server.ListRegistrarsAction.FINGERPRINT_ONLY_PARAM;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.beust.jcommander.ParameterException;
import com.google.common.collect.ImmutableMap;
import com.google.common.net.MediaType;
import google.registry.tools.server.ListRegistrarsAction;
import org.junit.jupiter.api.Test;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * Unit tests for {@link ListRegistrarsCommand}.
 *
 * @see ListObjectsCommandTestCase
 */
class ListRegistrarsCommandTest extends ListObjectsCommandTestCase<ListRegistrarsCommand> {

  @Override
  final String getTaskPath() {
    return ListRegistrarsAction.PATH;
  }

  @Test
  void testRun_fingerprintOnly() throws Exception {
    runCommand("--fingerprint_only");
    verify(connection)
        .sendPostRequest(
            eq(getTaskPath()),
            eq(ImmutableMap.of(FINGERPRINT_ONLY_PARAM, true)),
            eq(MediaType.PLAIN_TEXT_UTF_8),
            eq(new byte[0]));
  }

  @Test
  void testRun_fingerprintOnlyWithOtherParameters() throws Exception {
    runCommand(
        "--fingerprint_only",
        "--fields=clientCertificateHash,allowedEppClientCertificateHostnames",
        "--header=true",
        "--full_field_names");
    verify(connection)
        .sendPostRequest(
            eq(getTaskPath()),
            eq(
                ImmutableMap.of(
                    FIELDS_PARAM,
                    "clientCertificateHash,allowedEppClientCertificateHostnames",
                    PRINT_HEADER_ROW_PARAM,
                    true,
                    FULL_FIELD_NAMES_PARAM,
                    true,
                    FINGERPRINT_ONLY_PARAM,
                    true)),
            eq(MediaType.PLAIN_TEXT_UTF_8),
            eq(new byte[0]));
  }

  @Test
  @MockitoSettings(strictness = Strictness.LENIENT)
  void testRun_fingerprintOnly_printsReturnedLines() throws Exception {
    doReturn(
            JSON_SAFETY_PREFIX
                + "{\"status\":\"success\",\"lines\":[\"NewRegistrar\",\"TheRegistrar\"]}")
        .when(connection)
        .sendPostRequest(
            eq(getTaskPath()),
            eq(ImmutableMap.of(FINGERPRINT_ONLY_PARAM, true)),
            eq(MediaType.PLAIN_TEXT_UTF_8),
            eq(new byte[0]));
    runCommand("--fingerprint_only");
    assertStdoutIs("NewRegistrar\nTheRegistrar\n");
  }

  @Test
  @MockitoSettings(strictness = Strictness.LENIENT)
  void testFailure_fingerprintOnlyWithValue() {
    assertThrows(ParameterException.class, () -> runCommand("--fingerprint_only=true"));
    assertThrows(ParameterException.class, () -> runCommand("--fingerprint_only=false"));
    verifyNoInteractions(connection);
  }
}
