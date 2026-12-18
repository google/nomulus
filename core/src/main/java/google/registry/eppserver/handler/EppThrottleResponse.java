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
import google.registry.model.eppoutput.Result;
import google.registry.xml.XmlTransformer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import javax.xml.stream.XMLStreamWriter;

/**
 * Builds synthetic RFC 5730 EPP error responses for transport-layer quota rejections in the
 * integrated EPP server.
 *
 * <p>Serializes a closed set of responses with {@link XMLStreamWriter} rather than {@code
 * EppXmlTransformer.marshal(..., ValidationMode.LENIENT)}. While {@code LENIENT} marshaling already
 * skips XSD validation and database access, {@link XMLStreamWriter} also avoids per-rejection JAXB
 * marshaller allocation and omits the unused extension {@code xmlns:*} declarations emitted on
 * {@code <epp>} by the shared {@code JAXBContext}.
 */
final class EppThrottleResponse {

  /** Closed set of transport-layer EPP quota rejection responses. */
  enum ThrottleError {
    RATE_LIMIT(Result.Code.COMMAND_USE_ERROR, "Command rate limit exceeded; please slow down"),
    RATE_LIMIT_CLOSING(
        Result.Code.SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION,
        "Command rate limit exceeded; server closing connection"),
    SESSION_LIMIT_CLOSING(
        Result.Code.SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION,
        Result.Code.SESSION_LIMIT_EXCEEDED_CLOSING_CONNECTION.msg);

    final Result.Code code;
    final String message;

    ThrottleError(Result.Code code, String message) {
      this.code = code;
      this.message = message;
    }
  }

  /** Transaction IDs extracted from an EPP {@code /epp/response/trID} element. */
  record ResponseTrids(Optional<String> clientTrid, Optional<String> serverTrid) {}

  // RFC 5730 commandType places <clTRID> as the final child of <command>, so scanning only the
  // trailing 4,096 characters keeps extraction O(1) even on large frames.
  static final int MAX_CLTRID_SCAN_CHARS = 4096;

  private static final String EPP_NAMESPACE = "urn:ietf:params:xml:ns:epp-1.0";
  private static final XMLInputFactory XML_INPUT_FACTORY = XmlTransformer.createXmlInputFactory();
  private static final XMLOutputFactory XML_OUTPUT_FACTORY = XMLOutputFactory.newDefaultFactory();
  private static final ResponseTrids EMPTY_RESPONSE_TRIDS =
      new ResponseTrids(Optional.empty(), Optional.empty());

  // Bounds defined by RFC 5730 trIDStringType (xsd:token with length 3..64).
  private static final int MIN_TRID_LENGTH = 3;
  private static final int MAX_TRID_LENGTH = 64;

  private static final CharMatcher XML_WHITESPACE = CharMatcher.anyOf(" \t\r\n");

  // Strictly bounded, non-nested pattern matching a trailing <clTRID> (optional matching XML
  // namespace prefix up to 32 chars, up to 128 raw body chars for surrounding xsd:token
  // whitespace) anchored directly to </command></epp> and end-of-input so occurrences inside
  // comments, CDATA, extensions, or earlier elements cannot match.
  private static final Pattern CLTRID_PATTERN =
      Pattern.compile(
          "<((?:[A-Za-z_][A-Za-z0-9._-]{0,31}:)?)clTRID>([^<]{1,128})</\\1clTRID>"
              + "[ \\t\\r\\n]*</\\1command>[ \\t\\r\\n]*"
              + "</(?:[A-Za-z_][A-Za-z0-9._-]{0,31}:)?epp>[ \\t\\r\\n]*\\z");

  private EppThrottleResponse() {}

  /**
   * Extracts and validates the trailing {@code <clTRID>} from an EPP command XML string.
   *
   * <p>Scans only the trailing 4,096 characters ({@link #MAX_CLTRID_SCAN_CHARS}), requires {@code
   * <clTRID>} (with no attributes) to immediately precede the closing {@code </command></epp>} and
   * end-of-input (modulo XML whitespace) so comments, CDATA, extensions, and earlier elements
   * cannot match or be used as fallbacks, and normalizes whitespace per {@code xsd:token}. Returns
   * {@link Optional#empty()} if missing, followed by a trailing comment, or unsafe to echo
   * (omitting {@code <clTRID>} is valid per {@code epp.xsd}).
   */
  static Optional<String> extractClientTrid(String xml) {
    checkNotNull(xml, "xml");
    String tail =
        xml.length() > MAX_CLTRID_SCAN_CHARS
            ? xml.substring(xml.length() - MAX_CLTRID_SCAN_CHARS)
            : xml;
    Matcher matcher = CLTRID_PATTERN.matcher(tail);
    if (!matcher.find()) {
      return Optional.empty();
    }
    String candidate = XML_WHITESPACE.trimAndCollapseFrom(matcher.group(2), ' ');
    return isSafeTrid(candidate) ? Optional.of(candidate) : Optional.empty();
  }

  /**
   * Extracts {@code /epp/response/trID/clTRID} and {@code /epp/response/trID/svTRID} (strictly in
   * the EPP 1.0 namespace) from a serialized EPP response payload using an XXE-hardened StAX
   * reader.
   *
   * <p>Both values are whitespace-normalized per {@code xsd:token}. {@code clientTrid} is
   * additionally restricted to safe printable ASCII tokens without XML metacharacters so it always
   * satisfies {@link #buildErrorResponse}; {@code serverTrid} is retained whenever non-empty
   * (callers must pass it through {@link #encodeForLog} before logging). Returns empty optionals on
   * empty input, DTD declarations, or malformed XML.
   */
  static ResponseTrids extractResponseTrids(byte[] responseXml) {
    checkNotNull(responseXml, "responseXml");
    if (responseXml.length == 0) {
      return EMPTY_RESPONSE_TRIDS;
    }
    Optional<String> clientTrid = Optional.empty();
    Optional<String> serverTrid = Optional.empty();
    // Track exact element depth and whether each ancestor along /epp/response/trID matched in
    // EPP_NAMESPACE so elements in extensions, other namespaces, or deeper paths cannot match.
    int depth = 0;
    boolean inEpp = false;
    boolean inResponse = false;
    boolean inTrid = false;
    String activeField = null;
    StringBuilder activeText = null;
    try {
      XMLStreamReader reader =
          XML_INPUT_FACTORY.createXMLStreamReader(new ByteArrayInputStream(responseXml));
      try {
        while (reader.hasNext()) {
          int event = reader.next();
          if (event == XMLStreamConstants.DTD) {
            // SUPPORT_DTD=false still emits a DTD event in the JDK StAX parser when no entity is
            // referenced; reject any DTD-bearing payload outright.
            return EMPTY_RESPONSE_TRIDS;
          } else if (event == XMLStreamConstants.START_ELEMENT) {
            depth++;
            boolean isEppNs = EPP_NAMESPACE.equals(reader.getNamespaceURI());
            String localName = reader.getLocalName();
            if (depth == 1) {
              inEpp = isEppNs && localName.equals("epp");
            } else if (depth == 2) {
              inResponse = inEpp && isEppNs && localName.equals("response");
            } else if (depth == 3) {
              inTrid = inResponse && isEppNs && localName.equals("trID");
            } else if (depth == 4
                && inTrid
                && isEppNs
                && (localName.equals("clTRID") || localName.equals("svTRID"))) {
              activeField = localName;
              activeText = new StringBuilder();
            } else if (depth > 4 && activeText != null) {
              // Unexpected child element inside clTRID/svTRID; discard its text.
              activeField = null;
              activeText = null;
            }
          } else if ((event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA)
              && activeText != null
              && depth == 4) {
            activeText.append(reader.getText());
          } else if (event == XMLStreamConstants.END_ELEMENT) {
            if (depth == 4 && activeText != null) {
              String normalized = XML_WHITESPACE.trimAndCollapseFrom(activeText.toString(), ' ');
              if ("clTRID".equals(activeField)) {
                clientTrid = isSafeTrid(normalized) ? Optional.of(normalized) : Optional.empty();
              } else if ("svTRID".equals(activeField)) {
                serverTrid = normalized.isEmpty() ? Optional.empty() : Optional.of(normalized);
              }
              activeField = null;
              activeText = null;
            } else if (depth == 3) {
              inTrid = false;
            } else if (depth == 2) {
              inResponse = false;
            } else if (depth == 1) {
              inEpp = false;
            }
            depth--;
          }
        }
      } finally {
        reader.close();
      }
    } catch (XMLStreamException e) {
      return EMPTY_RESPONSE_TRIDS;
    }
    return new ResponseTrids(clientTrid, serverTrid);
  }

  /**
   * Generates a local, unpredictable 36-character server transaction ID without database access or
   * leaking instance identity or request volume.
   */
  static String newServerTrid() {
    return UUID.randomUUID().toString();
  }

  /**
   * Builds a UTF-8 EPP error {@code <response>} payload using {@link XMLStreamWriter} with only the
   * default EPP namespace declared on {@code <epp>}.
   *
   * @throws IllegalArgumentException if {@code serverTrid} or a present {@code clientTrid} is not a
   *     safe printable ASCII {@code trIDStringType} token without XML metacharacters
   */
  static byte[] buildErrorResponse(
      ThrottleError error, Optional<String> clientTrid, String serverTrid) {
    checkNotNull(error, "error");
    checkNotNull(clientTrid, "clientTrid");
    checkNotNull(serverTrid, "serverTrid");
    checkArgument(isSafeTrid(serverTrid), "Invalid server transaction ID");
    clientTrid.ifPresent(trid -> checkArgument(isSafeTrid(trid), "Invalid client transaction ID"));

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try {
      XMLStreamWriter writer = XML_OUTPUT_FACTORY.createXMLStreamWriter(out, UTF_8.name());
      try {
        writer.writeStartDocument(UTF_8.name(), "1.0");
        writer.writeStartElement("epp");
        writer.writeDefaultNamespace(EPP_NAMESPACE);
        writer.writeStartElement("response");
        writer.writeStartElement("result");
        writer.writeAttribute("code", Integer.toString(error.code.code));
        writer.writeStartElement("msg");
        writer.writeCharacters(error.message);
        writer.writeEndElement();
        writer.writeEndElement();
        writer.writeStartElement("trID");
        if (clientTrid.isPresent()) {
          writer.writeStartElement("clTRID");
          writer.writeCharacters(clientTrid.get());
          writer.writeEndElement();
        }
        writer.writeStartElement("svTRID");
        writer.writeCharacters(serverTrid);
        writer.writeEndElement();
        writer.writeEndElement();
        writer.writeEndElement();
        writer.writeEndElement();
        writer.writeEndDocument();
        writer.flush();
      } finally {
        writer.close();
      }
    } catch (XMLStreamException e) {
      throw new IllegalStateException("Failed to serialize EPP throttle response", e);
    }
    return out.toByteArray();
  }

  /**
   * Replaces CR, LF, Unicode line/paragraph separators (U+2028/U+2029), and other ISO control
   * characters with underscores to prevent log injection.
   */
  static String sanitizeForLog(String value) {
    checkNotNull(value, "value");
    // Replace CR, LF, and Unicode line/paragraph separators explicitly so static log-injection
    // analyzers recognize the sanitizer, then replace any remaining ISO control characters.
    return CharMatcher.javaIsoControl()
        .replaceFrom(
            value
                .replace('\r', '_')
                .replace('\n', '_')
                .replace('\u2028', '_')
                .replace('\u2029', '_'),
            '_');
  }

  /**
   * Sanitizes and URL-encodes an untrusted value (such as {@code clTRID}) for {@code key=value} log
   * lines so delimiters cannot spoof adjacent fields or match substring filters.
   */
  static String encodeForLog(String value) {
    return URLEncoder.encode(sanitizeForLog(value), UTF_8);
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
