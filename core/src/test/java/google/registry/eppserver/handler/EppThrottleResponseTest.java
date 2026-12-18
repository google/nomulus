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
import static google.registry.eppserver.handler.EppThrottleResponse.ThrottleError.RATE_LIMIT;
import static google.registry.eppserver.handler.EppThrottleResponse.ThrottleError.RATE_LIMIT_CLOSING;
import static google.registry.eppserver.handler.EppThrottleResponse.buildErrorResponse;
import static google.registry.eppserver.handler.EppThrottleResponse.encodeForLog;
import static google.registry.eppserver.handler.EppThrottleResponse.extractClientTrid;
import static google.registry.eppserver.handler.EppThrottleResponse.extractResponseTrids;
import static google.registry.eppserver.handler.EppThrottleResponse.newServerTrid;
import static google.registry.eppserver.handler.EppThrottleResponse.sanitizeForLog;
import static google.registry.xml.ValidationMode.STRICT;
import static google.registry.xml.XmlTestUtils.assertXmlEqualsIgnoreHeader;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertThrows;

import google.registry.eppserver.handler.EppThrottleResponse.ResponseTrids;
import google.registry.eppserver.handler.EppThrottleResponse.ThrottleError;
import google.registry.model.eppcommon.EppXmlTransformer;
import google.registry.model.eppcommon.Trid;
import google.registry.model.eppoutput.EppOutput;
import google.registry.model.eppoutput.EppResponse;
import google.registry.model.eppoutput.Result;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for {@link EppThrottleResponse}. */
class EppThrottleResponseTest {

  private static void assertMatchesJaxb(ThrottleError error, Optional<String> clientTrid)
      throws Exception {
    String actual = new String(buildErrorResponse(error, clientTrid, "SRV-67890"), UTF_8);
    EppXmlTransformer.validateOutput(actual);
    // XMLStreamWriter.writeStartDocument omits standalone="yes" (which XmlTestUtils.assertXmlEquals
    // requires), so assert the UTF-8 XML 1.0 declaration and minimal <epp> namespace explicitly.
    assertThat(actual)
        .startsWith(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\">");
    assertThat(actual).doesNotContain("xmlns:");
    EppOutput eppOutput =
        EppOutput.create(
            new EppResponse.Builder()
                .setResult(Result.create(error.code, error.message))
                .setTrid(Trid.create(clientTrid.orElse(null), "SRV-67890"))
                .build());
    String expected = new String(EppXmlTransformer.marshal(eppOutput, STRICT), UTF_8);
    assertXmlEqualsIgnoreHeader(expected, actual);
  }

  @Test
  void testExtractClientTrid_standard() {
    String xml = "<epp><command><check/><clTRID>ABC-12345</clTRID></command></epp>";
    assertThat(extractClientTrid(xml)).hasValue("ABC-12345");
    String withWhitespace =
        "<epp><command><check/><clTRID>ABC-12345</clTRID>\r\n  </command>\t\n</epp> \n";
    assertThat(extractClientTrid(withWhitespace)).hasValue("ABC-12345");
  }

  @Test
  void testExtractClientTrid_namespacePrefixed() {
    assertThat(
            extractClientTrid(
                "<epp:epp><epp:command><epp:clTRID>ABC-12345</epp:clTRID></epp:command></epp:epp>"))
        .hasValue("ABC-12345");
    assertThat(
            extractClientTrid(
                "<_ns-1.a:epp><_ns-1.a:command><_ns-1.a:clTRID>XYZ_999</_ns-1.a:clTRID>"
                    + "</_ns-1.a:command></_ns-1.a:epp>"))
        .hasValue("XYZ_999");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "<epp><a:command><a:clTRID>ABC-12345</b:clTRID></a:command></epp>",
        "<epp:epp><epp:command><epp:clTRID>ABC-12345</clTRID></epp:command></epp:epp>",
        "<epp><command><clTRID>ABC-12345</epp:clTRID></command></epp>",
        "<epp:epp><command><epp:clTRID>ABC-12345</epp:clTRID></command></epp:epp>",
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
    assertThat(
            extractClientTrid("<epp><command><clTRID>" + minLength + "</clTRID></command></epp>"))
        .hasValue(minLength);
    assertThat(
            extractClientTrid("<epp><command><clTRID>" + maxLength + "</clTRID></command></epp>"))
        .hasValue(maxLength);
    assertThat(extractClientTrid("<epp><command><clTRID>" + tooLong + "</clTRID></command></epp>"))
        .isEmpty();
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
    assertThat(extractClientTrid("<epp><command><clTRID>" + rawTrid + "</clTRID></command></epp>"))
        .isEmpty();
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

  @ParameterizedTest
  @ValueSource(
      strings = {
        "<epp><command><check/><!-- <clTRID>COMMENT-1</clTRID> --></command></epp>",
        "<epp><command><login><pw><![CDATA[<clTRID>SECRET-123</clTRID>]]></pw></login>"
            + "</command></epp>",
        "<epp><command><create><domain:pw><![CDATA[<clTRID>SECRET-123</clTRID>]]></domain:pw>"
            + "</create></command></epp>",
        "<epp><command><check/><extension><ext:clTRID>EXT-123</ext:clTRID></extension>"
            + "</command></epp>",
        "<epp><command><check/><clTRID>REAL-1</clTRID>"
            + "<!-- <clTRID>FAKE-999</clTRID> --></command></epp>",
        "<epp><command><check/><clTRID>REAL-1</clTRID></command></epp>"
            + "<!-- <clTRID>FAKE-999</clTRID> -->",
        "<epp><command><!-- <clTRID>FIRST-1</clTRID> --><clTRID></clTRID></command></epp>",
        "<epp><command><!-- <clTRID>FIRST-1</clTRID> -->"
            + "<clTRID xmlns=\"urn:ietf:params:xml:ns:epp-1.0\">ATTR-1</clTRID></command></epp>",
      })
  void testExtractClientTrid_unanchoredOrEmbedded_returnsEmpty(String xml) {
    assertThat(extractClientTrid(xml)).isEmpty();
  }

  @Test
  void testExtractClientTrid_oversizedTrailingDoesNotFallBackToEarlierComment() {
    String xml =
        "<epp><command><!-- <clTRID>FIRST-1</clTRID> --><clTRID>"
            + "a".repeat(129)
            + "</clTRID></command></epp>";
    assertThat(extractClientTrid(xml)).isEmpty();

    String paddedXml =
        "<epp><command><!-- <clTRID>FIRST-1</clTRID> --><clTRID>"
            + " ".repeat(126)
            + "ABC</clTRID></command></epp>";
    assertThat(extractClientTrid(paddedXml)).isEmpty();
  }

  @Test
  void testExtractClientTrid_largerThanScanWindow_scansOnlyTail() {
    String padding = "x".repeat(MAX_CLTRID_SCAN_CHARS + 100);
    String withTrailing =
        "<epp><command><clTRID>EARLY-1</clTRID>"
            + padding
            + "<clTRID>TAIL-2</clTRID></command></epp>";
    assertThat(extractClientTrid(withTrailing)).hasValue("TAIL-2");

    // Whitespace padding keeps <clTRID> anchored to </command></epp> while pushing it outside the
    // trailing scan window.
    String onlyEarly =
        "<epp><command><clTRID>EARLY-1</clTRID>"
            + " ".repeat(MAX_CLTRID_SCAN_CHARS + 100)
            + "</command></epp>";
    assertThat(extractClientTrid(onlyEarly)).isEmpty();
  }

  @Test
  void testExtractResponseTrids_validAndPrefixedAndNormalized() {
    String xml =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\">"
            + "<response><result code=\"1000\"><msg>Command completed successfully</msg></result>"
            + "<trID><clTRID>  ABC \t\n 123 </clTRID><svTRID> SRV-1\r\n  2 </svTRID></trID>"
            + "</response></epp>";
    assertThat(extractResponseTrids(xml.getBytes(UTF_8)))
        .isEqualTo(new ResponseTrids(Optional.of("ABC 123"), Optional.of("SRV-1 2")));

    String prefixed =
        "<epp:epp xmlns:epp=\"urn:ietf:params:xml:ns:epp-1.0\">"
            + "<epp:response><epp:trID><epp:clTRID>PRE-1</epp:clTRID>"
            + "<epp:svTRID>SRV-9</epp:svTRID></epp:trID></epp:response></epp:epp>";
    assertThat(extractResponseTrids(prefixed.getBytes(UTF_8)))
        .isEqualTo(new ResponseTrids(Optional.of("PRE-1"), Optional.of("SRV-9")));
  }

  @Test
  void testExtractResponseTrids_missingClTridAndBlankSvTrid() {
    String missingClTrid =
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\">"
            + "<response><trID><svTRID>SRV-123</svTRID></trID></response></epp>";
    assertThat(extractResponseTrids(missingClTrid.getBytes(UTF_8)))
        .isEqualTo(new ResponseTrids(Optional.empty(), Optional.of("SRV-123")));

    String blankSvTrid =
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\">"
            + "<response><trID><clTRID>ABC-123</clTRID><svTRID>   </svTRID></trID></response>"
            + "</epp>";
    assertThat(extractResponseTrids(blankSvTrid.getBytes(UTF_8)))
        .isEqualTo(new ResponseTrids(Optional.of("ABC-123"), Optional.empty()));
  }

  @Test
  void testExtractResponseTrids_entityEscapedSafeClTrid() {
    String xml =
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\">"
            + "<response><trID><clTRID>ABC&#45;123</clTRID><svTRID>SRV-1</svTRID></trID>"
            + "</response></epp>";
    assertThat(extractResponseTrids(xml.getBytes(UTF_8)))
        .isEqualTo(new ResponseTrids(Optional.of("ABC-123"), Optional.of("SRV-1")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"ABC&amp;123", "ABC&lt;123", "ABC&gt;123", "ABC&#233;123", "ab", ""})
  void testExtractResponseTrids_unsafeOrInvalidClTrid_omitted(String rawClTrid) {
    String xml =
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\">"
            + "<response><trID><clTRID>"
            + rawClTrid
            + "</clTRID><svTRID>SRV-1</svTRID></trID></response></epp>";
    assertThat(extractResponseTrids(xml.getBytes(UTF_8)))
        .isEqualTo(new ResponseTrids(Optional.empty(), Optional.of("SRV-1")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "<epp><response><trID><clTRID>NO-NS</clTRID><svTRID>SRV-1</svTRID></trID></response></epp>",
        "<epp xmlns=\"urn:example:other\"><response><trID><clTRID>BAD-NS</clTRID>"
            + "<svTRID>SRV-1</svTRID></trID></response></epp>",
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\"><response>"
            + "<trID xmlns=\"urn:example:other\"><clTRID>BAD-TRID</clTRID>"
            + "<svTRID>SRV-1</svTRID></trID></response></epp>",
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\"><response><trID>"
            + "<ext:clTRID xmlns:ext=\"urn:example:other\">EXT-1</ext:clTRID>"
            + "<ext:svTRID xmlns:ext=\"urn:example:other\">EXT-2</ext:svTRID>"
            + "</trID></response></epp>",
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\"><response><extension><trID>"
            + "<clTRID>NESTED-1</clTRID><svTRID>NESTED-2</svTRID>"
            + "</trID></extension></response></epp>",
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\"><other><trID>"
            + "<clTRID>WRONG-1</clTRID><svTRID>WRONG-2</svTRID></trID></other></epp>",
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\"><response><trID>"
            + "<clTRID>BAD<child/>1</clTRID><svTRID>BAD<child/>2</svTRID>"
            + "</trID></response></epp>",
      })
  void testExtractResponseTrids_wrongNamespaceOrPath_ignored(String xml) {
    assertThat(extractResponseTrids(xml.getBytes(UTF_8)))
        .isEqualTo(new ResponseTrids(Optional.empty(), Optional.empty()));
  }

  @Test
  void testExtractResponseTrids_ignoresComments() {
    String xml =
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\"><response><trID>"
            + "<!-- <clTRID>FAKE-1</clTRID> -->"
            + "<clTRID>ABC<!-- mid -->-123</clTRID>"
            + "<!-- <clTRID>FAKE-2</clTRID> -->"
            + "<svTRID>SRV-1</svTRID>"
            + "</trID></response><!-- <svTRID>FAKE-3</svTRID> --></epp>";
    assertThat(extractResponseTrids(xml.getBytes(UTF_8)))
        .isEqualTo(new ResponseTrids(Optional.of("ABC-123"), Optional.of("SRV-1")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "not xml",
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\"><response><trID><clTRID>ABC-123",
        "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\"><response><trID>"
            + "<clTRID>ABC-123</clTRID><svTRID>SRV-1</svTRID></trID></response><unclosed>",
        "<!DOCTYPE epp [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
            + "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\"><response><trID>"
            + "<clTRID>&xxe;</clTRID><svTRID>SRV-1</svTRID></trID></response></epp>",
        "<!DOCTYPE epp SYSTEM \"http://example.invalid/epp.dtd\">"
            + "<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\"><response><trID>"
            + "<clTRID>ABC-123</clTRID><svTRID>SRV-1</svTRID></trID></response></epp>",
      })
  void testExtractResponseTrids_emptyMalformedOrDtd_returnsEmpty(String xml) {
    assertThat(extractResponseTrids(xml.getBytes(UTF_8)))
        .isEqualTo(new ResponseTrids(Optional.empty(), Optional.empty()));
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

  @ParameterizedTest
  @EnumSource(ThrottleError.class)
  void testBuildErrorResponse_matchesJaxbAndSchema(ThrottleError error) throws Exception {
    assertMatchesJaxb(error, Optional.of("ABC-12345"));
    assertMatchesJaxb(error, Optional.empty());
  }

  @Test
  void testBuildErrorResponse_echoesRawClTridWithoutUrlEncoding() throws Exception {
    String trid = "x, registrar=Victim, closing=true";
    assertThat(extractClientTrid("<epp><command><clTRID>" + trid + "</clTRID></command></epp>"))
        .hasValue(trid);
    String actual =
        new String(buildErrorResponse(RATE_LIMIT, Optional.of(trid), "SRV-67890"), UTF_8);
    assertThat(actual).contains("<clTRID>" + trid + "</clTRID>");
    assertMatchesJaxb(RATE_LIMIT, Optional.of(trid));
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
        () -> buildErrorResponse(RATE_LIMIT, Optional.empty(), invalidTrid));
    assertThrows(
        IllegalArgumentException.class,
        () -> buildErrorResponse(RATE_LIMIT, Optional.of(invalidTrid), "SRV-67890"));
  }

  @Test
  void testBuildErrorResponse_rejectsTooLongTrids() {
    String tooLong = "a".repeat(65);
    assertThrows(
        IllegalArgumentException.class,
        () -> buildErrorResponse(RATE_LIMIT_CLOSING, Optional.empty(), tooLong));
    assertThrows(
        IllegalArgumentException.class,
        () -> buildErrorResponse(RATE_LIMIT_CLOSING, Optional.of(tooLong), "SRV-67890"));
  }

  @Test
  void testSanitizeForLog_replacesControlCharactersAndLineSeparators() {
    assertThat(sanitizeForLog("TheRegistrar-1")).isEqualTo("TheRegistrar-1");
    assertThat(sanitizeForLog("a\rb\nc\td\u0000e\u001bf\u007fg\u0085h\u2028i\u2029j"))
        .isEqualTo("a_b_c_d_e_f_g_h_i_j");
  }

  @Test
  void testEncodeForLog_preventsFieldSpoofing() {
    assertThat(encodeForLog("ABC-12345")).isEqualTo("ABC-12345");
    String encoded = encodeForLog("x, registrar=Victim, closing=true");
    assertThat(encoded).isEqualTo("x%2C+registrar%3DVictim%2C+closing%3Dtrue");
    assertThat(encoded).doesNotContain("registrar=Victim");
    assertThat(encodeForLog("a\r\nb\u2028c\u2029d")).isEqualTo("a__b_c_d");
  }
}
