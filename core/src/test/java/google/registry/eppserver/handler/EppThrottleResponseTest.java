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

package google.registry.eppserver.handler;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.eppserver.handler.EppThrottleResponse.MAX_CLTRID_SCAN_CHARS;
import static google.registry.eppserver.handler.EppThrottleResponse.RATE_LIMIT_CLOSING_MESSAGE;
import static google.registry.eppserver.handler.EppThrottleResponse.RATE_LIMIT_MESSAGE;
import static google.registry.eppserver.handler.EppThrottleResponse.SESSION_LIMIT_CLOSING_MESSAGE;
import static google.registry.eppserver.handler.EppThrottleResponse.buildErrorResponse;
import static google.registry.eppserver.handler.EppThrottleResponse.extractClientTrid;
import static google.registry.eppserver.handler.EppThrottleResponse.newServerTrid;
import static google.registry.eppserver.handler.EppThrottleResponse.sanitizeForLog;
import static google.registry.model.eppoutput.Result.Code.COMMAND_USE_ERROR;
import static google.registry.model.eppoutput.Result.Code.SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION;
import static google.registry.model.eppoutput.Result.Code.SUCCESS;
import static google.registry.model.eppoutput.Result.Code.SUCCESS_AND_CLOSE;
import static google.registry.xml.ValidationMode.STRICT;
import static google.registry.xml.XmlTestUtils.assertXmlEquals;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertThrows;

import google.registry.model.eppcommon.EppXmlTransformer;
import google.registry.model.eppcommon.Trid;
import google.registry.model.eppoutput.EppOutput;
import google.registry.model.eppoutput.EppResponse;
import google.registry.model.eppoutput.Result;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for {@link EppThrottleResponse}. */
class EppThrottleResponseTest {

  private static void assertMatchesJaxb(
      Result.Code code, String message, Optional<String> clientTrid) throws Exception {
    String actual = new String(buildErrorResponse(code, message, clientTrid, "SRV-67890"), UTF_8);
    EppXmlTransformer.validateOutput(actual);
    EppOutput eppOutput =
        EppOutput.create(
            new EppResponse.Builder()
                .setResult(Result.create(code, message))
                .setTrid(Trid.create(clientTrid.orElse(null), "SRV-67890"))
                .build());
    String expected = new String(EppXmlTransformer.marshal(eppOutput, STRICT), UTF_8);
    assertXmlEquals(expected, actual);
    // JAXB emits all unused extension xmlns:* declarations registered on EppResponse's context;
    // verify exact byte-for-byte parity on the declaration, indentation, elements, and escaping.
    assertThat(actual)
        .isEqualTo(
            expected.replaceFirst("<epp [^>]+>", "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\">"));
  }

  @Test
  void testExtractClientTrid_standard() {
    String xml = "<epp><command><check/><clTRID>ABC-12345</clTRID></command></epp>";
    assertThat(extractClientTrid(xml)).hasValue("ABC-12345");
  }

  @Test
  void testExtractClientTrid_namespacePrefixed() {
    assertThat(extractClientTrid("<epp:epp><epp:clTRID>ABC-12345</epp:clTRID></epp:epp>"))
        .hasValue("ABC-12345");
    assertThat(extractClientTrid("<_ns-1.a:clTRID>XYZ_999</_ns-1.a:clTRID>")).hasValue("XYZ_999");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "<a:clTRID>ABC-12345</b:clTRID>",
        "<epp:clTRID>ABC-12345</clTRID>",
        "<clTRID>ABC-12345</epp:clTRID>",
      })
  void testExtractClientTrid_mismatchedPrefix_ignored(String xml) {
    assertThat(extractClientTrid(xml)).isEmpty();
  }

  @Test
  void testExtractClientTrid_normalizesWhitespacePerXsdToken() {
    String xml = "<epp><command><clTRID>  \t\r\n ABC \t\r\n  12345 \n </clTRID></command></epp>";
    assertThat(extractClientTrid(xml)).hasValue("ABC 12345");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "<epp><command><check/></command></epp>",
        "<epp><command><clTRID></clTRID></command></epp>",
        "<epp><command><clTRID>   \t\r\n  </clTRID></command></epp>",
        "<epp><command><clTRID>ab</clTRID></command></epp>",
        "<epp><command><clTRID>  ab  </clTRID></command></epp>",
      })
  void testExtractClientTrid_missingOrTooShort_returnsEmpty(String xml) {
    assertThat(extractClientTrid(xml)).isEmpty();
  }

  @Test
  void testExtractClientTrid_lengthBoundaries() {
    String minLength = "a".repeat(3);
    String maxLength = "b".repeat(64);
    String tooLong = "c".repeat(65);
    assertThat(extractClientTrid("<clTRID>" + minLength + "</clTRID>")).hasValue(minLength);
    assertThat(extractClientTrid("<clTRID>" + maxLength + "</clTRID>")).hasValue(maxLength);
    assertThat(extractClientTrid("<clTRID>" + tooLong + "</clTRID>")).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "abc&def",
        "abc&amp;def",
        "abc>def",
        "abc]]>def",
        "abc\"def",
        "abc'def",
        "abc<def",
        "abc\u0000def",
        "abc\u0007def",
        "abc\u001bdef",
        "abc\u007fdef",
        "abc\u00e9def",
        "abc\u2603def",
      })
  void testExtractClientTrid_unsafeCharacters_returnsEmpty(String rawTrid) {
    assertThat(extractClientTrid("<epp><clTRID>" + rawTrid + "</clTRID></epp>")).isEmpty();
  }

  @Test
  void testExtractClientTrid_multipleOccurrences_picksLast() {
    String xml =
        "<epp><command><!-- <clTRID>FIRST-1</clTRID> -->"
            + "<clTRID>SECOND-2</clTRID></command></epp>";
    assertThat(extractClientTrid(xml)).hasValue("SECOND-2");
  }

  @Test
  void testExtractClientTrid_multipleOccurrences_invalidLastReturnsEmpty() {
    String xml =
        "<epp><command><!-- <clTRID>FIRST-1</clTRID> -->"
            + "<clTRID>bad&amp;id</clTRID></command></epp>";
    assertThat(extractClientTrid(xml)).isEmpty();
  }

  @Test
  void testExtractClientTrid_largerThanScanWindow_scansOnlyTail() {
    String padding = "x".repeat(MAX_CLTRID_SCAN_CHARS + 100);
    String withTrailing =
        "<epp><clTRID>EARLY-1</clTRID>" + padding + "<clTRID>TAIL-2</clTRID></epp>";
    assertThat(extractClientTrid(withTrailing)).hasValue("TAIL-2");

    String onlyEarly = "<epp><clTRID>EARLY-1</clTRID>" + padding + "</epp>";
    assertThat(extractClientTrid(onlyEarly)).isEmpty();
  }

  @Test
  void testNewServerTrid_returnsDistinctValidUuids() {
    String first = newServerTrid();
    String second = newServerTrid();
    assertThat(first).hasLength(36);
    assertThat(second).hasLength(36);
    assertThat(first).isNotEqualTo(second);
    assertThat(UUID.fromString(first).toString()).isEqualTo(first);
    assertThat(UUID.fromString(second).toString()).isEqualTo(second);
  }

  @Test
  void testBuildErrorResponse_matchesJaxbAndSchema_allShapes() throws Exception {
    assertMatchesJaxb(COMMAND_USE_ERROR, RATE_LIMIT_MESSAGE, Optional.of("ABC-12345"));
    assertMatchesJaxb(COMMAND_USE_ERROR, RATE_LIMIT_MESSAGE, Optional.empty());
    assertMatchesJaxb(
        SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION,
        RATE_LIMIT_CLOSING_MESSAGE,
        Optional.of("ABC-12345"));
    assertMatchesJaxb(
        SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION, RATE_LIMIT_CLOSING_MESSAGE, Optional.empty());
    assertMatchesJaxb(
        SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION,
        SESSION_LIMIT_CLOSING_MESSAGE,
        Optional.of("ABC-12345"));
    assertMatchesJaxb(
        SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION, SESSION_LIMIT_CLOSING_MESSAGE, Optional.empty());
  }

  @Test
  void testBuildErrorResponse_escapesMessageXmlMetacharacters() throws Exception {
    assertMatchesJaxb(COMMAND_USE_ERROR, "Rate limit <exceeded> & retry", Optional.empty());
  }

  @Test
  void testBuildErrorResponse_rejectsSuccessCodeAndEmptyMessage() {
    assertThrows(
        IllegalArgumentException.class,
        () -> buildErrorResponse(SUCCESS, "ok", Optional.empty(), "SRV-67890"));
    assertThrows(
        IllegalArgumentException.class,
        () -> buildErrorResponse(SUCCESS_AND_CLOSE, "bye", Optional.empty(), "SRV-67890"));
    assertThrows(
        IllegalArgumentException.class,
        () -> buildErrorResponse(COMMAND_USE_ERROR, "", Optional.empty(), "SRV-67890"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "ab",
        " abc",
        "abc ",
        "ab  cd",
        "ab\ncd",
        "ab\tcd",
        "ab<cd",
        "ab>cd",
        "ab&cd",
        "ab\"cd",
        "ab'cd",
        "ab\u007fcd",
        "ab\u00e9cd",
      })
  void testBuildErrorResponse_rejectsInvalidTrids(String invalidTrid) {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            buildErrorResponse(
                COMMAND_USE_ERROR, RATE_LIMIT_MESSAGE, Optional.empty(), invalidTrid));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            buildErrorResponse(
                COMMAND_USE_ERROR, RATE_LIMIT_MESSAGE, Optional.of(invalidTrid), "SRV-67890"));
  }

  @Test
  void testBuildErrorResponse_rejectsTooLongTrids() {
    String tooLong = "a".repeat(65);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            buildErrorResponse(
                SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION,
                RATE_LIMIT_CLOSING_MESSAGE,
                Optional.empty(),
                tooLong));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            buildErrorResponse(
                SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION,
                RATE_LIMIT_CLOSING_MESSAGE,
                Optional.of(tooLong),
                "SRV-67890"));
  }

  @Test
  void testSanitizeForLog_replacesControlCharacters() {
    assertThat(sanitizeForLog("TheRegistrar-1")).isEqualTo("TheRegistrar-1");
    assertThat(sanitizeForLog("a\rb\nc\td\u0000e\u001bf\u007fg\u0085h"))
        .isEqualTo("a_b_c_d_e_f_g_h");
  }
}
