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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.base.CharMatcher;
import com.google.common.xml.XmlEscapers;
import google.registry.model.eppoutput.Result;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds synthetic RFC 5730 EPP error responses for transport-layer quota rejections in the
 * integrated EPP server.
 *
 * <p>Formats responses directly to match JAXB {@code XmlTransformer} output without allocating a
 * JAXB marshaller, running XSD validation, parsing arbitrary XML, or opening a database transaction
 * on the hot reject path.
 */
final class EppThrottleResponse {

  /** Result message returned with {@link Result.Code#COMMAND_USE_ERROR} for throttled commands. */
  static final String RATE_LIMIT_MESSAGE = "Command rate limit exceeded; please slow down";

  /**
   * Result message returned with {@link Result.Code#SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION} when
   * repeated command-quota rejections close the connection.
   */
  static final String RATE_LIMIT_CLOSING_MESSAGE =
      "Command rate limit exceeded; server closing connection";

  /**
   * Result message returned with {@link Result.Code#SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION} when
   * a login exceeds the concurrent registrar connection limit.
   */
  static final String SESSION_LIMIT_CLOSING_MESSAGE =
      Result.Code.SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION.msg;

  // RFC 5730 commandType places <clTRID> as the final child of <command>, so scanning only the
  // trailing 4,096 characters keeps extraction O(1) even on large frames.
  static final int MAX_CLTRID_SCAN_CHARS = 4096;

  // Bounds defined by RFC 5730 trIDStringType (xsd:token with length 3..64).
  private static final int MIN_TRID_LENGTH = 3;
  private static final int MAX_TRID_LENGTH = 64;

  private static final CharMatcher XML_WHITESPACE = CharMatcher.anyOf(" \t\r\n");

  // Strictly bounded, non-nested pattern matching <clTRID> with an optional matching XML namespace
  // prefix (up to 32 chars) and up to 128 raw body chars to allow surrounding xsd:token whitespace.
  private static final Pattern CLTRID_PATTERN =
      Pattern.compile("<((?:[A-Za-z_][A-Za-z0-9._-]{0,31}:)?)clTRID>([^<]{1,128})</\\1clTRID>");

  private EppThrottleResponse() {}

  /**
   * Extracts and validates the trailing {@code <clTRID>} from an EPP XML string.
   *
   * <p>Scans only the trailing 4,096 characters ({@link #MAX_CLTRID_SCAN_CHARS}), keeps the last
   * match so an earlier occurrence inside a comment or CDATA section does not shadow the trailing
   * element, and normalizes whitespace per {@code xsd:token}. Returns {@link Optional#empty()} if
   * missing or unsafe to echo (omitting {@code <clTRID>} is valid per {@code epp.xsd}).
   */
  static Optional<String> extractClientTrid(String xml) {
    checkNotNull(xml, "xml");
    String tail =
        xml.length() > MAX_CLTRID_SCAN_CHARS
            ? xml.substring(xml.length() - MAX_CLTRID_SCAN_CHARS)
            : xml;
    Matcher matcher = CLTRID_PATTERN.matcher(tail);
    String lastMatch = null;
    while (matcher.find()) {
      lastMatch = matcher.group(2);
    }
    if (lastMatch == null) {
      return Optional.empty();
    }
    String candidate = XML_WHITESPACE.trimAndCollapseFrom(lastMatch, ' ');
    return isSafeTrid(candidate) ? Optional.of(candidate) : Optional.empty();
  }

  /**
   * Generates a local, unpredictable 36-character server transaction ID without database access or
   * leaking instance identity or request volume.
   */
  static String newServerTrid() {
    return UUID.randomUUID().toString();
  }

  /**
   * Builds a UTF-8 EPP error {@code <response>} payload formatted to match Nomulus's JAXB {@code
   * XmlTransformer} output (omitting unused extension namespace declarations on {@code <epp>}).
   *
   * @throws IllegalArgumentException if {@code code} is a success code, {@code message} is empty,
   *     or {@code serverTrid} or a present {@code clientTrid} is not a safe printable ASCII {@code
   *     trIDStringType} token without XML metacharacters
   */
  static byte[] buildErrorResponse(
      Result.Code code, String message, Optional<String> clientTrid, String serverTrid) {
    checkNotNull(code, "code");
    checkNotNull(message, "message");
    checkNotNull(clientTrid, "clientTrid");
    checkNotNull(serverTrid, "serverTrid");
    checkArgument(!code.isSuccess(), "Expected an error result code, got %s", code);
    checkArgument(!message.isEmpty(), "Message must not be empty");
    checkArgument(isSafeTrid(serverTrid), "Invalid server transaction ID");
    clientTrid.ifPresent(trid -> checkArgument(isSafeTrid(trid), "Invalid client transaction ID"));

    StringBuilder xml = new StringBuilder();
    xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
        .append("<epp xmlns=\"urn:ietf:params:xml:ns:epp-1.0\">\n")
        .append("    <response>\n")
        .append("        <result code=\"")
        .append(code.code)
        .append("\">\n")
        .append("            <msg>")
        .append(XmlEscapers.xmlContentEscaper().escape(message))
        .append("</msg>\n")
        .append("        </result>\n")
        .append("        <trID>\n");
    // Escaping is a no-op after isSafeTrid, and explicitly satisfies XML-injection analyzers.
    clientTrid.ifPresent(
        trid ->
            xml.append("            <clTRID>")
                .append(XmlEscapers.xmlContentEscaper().escape(trid))
                .append("</clTRID>\n"));
    xml.append("            <svTRID>")
        .append(XmlEscapers.xmlContentEscaper().escape(serverTrid))
        .append("</svTRID>\n")
        .append("        </trID>\n")
        .append("    </response>\n")
        .append("</epp>\n");
    return xml.toString().getBytes(UTF_8);
  }

  /**
   * Replaces CR, LF, and other ISO control characters with underscores to prevent log injection.
   */
  static String sanitizeForLog(String value) {
    checkNotNull(value, "value");
    // Replace CR and LF explicitly so static log-injection analyzers recognize the sanitizer, then
    // replace any remaining ISO control characters.
    return CharMatcher.javaIsoControl()
        .replaceFrom(value.replace('\r', '_').replace('\n', '_'), '_');
  }

  private static boolean isSafeTrid(String candidate) {
    int length = candidate.length();
    if (length < MIN_TRID_LENGTH || length > MAX_TRID_LENGTH) {
      return false;
    }
    if (candidate.charAt(0) == ' ' || candidate.charAt(length - 1) == ' ') {
      return false;
    }
    boolean previousWasSpace = false;
    for (int i = 0; i < length; i++) {
      char c = candidate.charAt(i);
      // Restrict to printable ASCII minus XML metacharacters to prevent XML injection, entity
      // double-escaping, "]]>", invalid XML 1.0 characters, and control-character log injection.
      if (c < 0x20 || c > 0x7E || c == '<' || c == '>' || c == '&' || c == '"' || c == '\'') {
        return false;
      }
      if (c == ' ') {
        if (previousWasSpace) {
          return false;
        }
        previousWasSpace = true;
      } else {
        previousWasSpace = false;
      }
    }
    return true;
  }
}
