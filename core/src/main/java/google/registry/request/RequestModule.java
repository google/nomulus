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

package google.registry.request;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.net.MediaType.JSON_UTF_8;
import static google.registry.dns.PublishDnsUpdatesAction.CLOUD_TASKS_RETRY_HEADER;
import static google.registry.model.tld.Tlds.assertTldExists;
import static google.registry.model.tld.Tlds.assertTldsExist;
import static google.registry.request.RequestParameters.PARAM_BATCH_SIZE;
import static google.registry.request.RequestParameters.PARAM_DRY_RUN;
import static google.registry.request.RequestParameters.extractBooleanParameter;
import static google.registry.request.RequestParameters.extractOptionalIntParameter;
import static google.registry.request.RequestParameters.extractRequiredHeader;
import static google.registry.request.RequestParameters.extractRequiredParameter;
import static google.registry.request.RequestParameters.extractSetOfParameters;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableSet;
import com.google.common.io.ByteStreams;
import com.google.common.net.MediaType;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;
import com.google.protobuf.ByteString;
import dagger.Module;
import dagger.Provides;
import google.registry.request.HttpException.BadRequestException;
import google.registry.request.HttpException.PayloadTooLargeException;
import google.registry.request.HttpException.UnsupportedMediaTypeException;
import google.registry.request.auth.AuthResult;
import google.registry.request.lock.LockHandler;
import google.registry.request.lock.LockHandlerImpl;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Map;
import java.util.Optional;

/** Dagger module for servlets. */
@Module
public final class RequestModule {

  public static final int MAX_PAYLOAD_BYTES = 50 * 1024 * 1024;

  private final HttpServletRequest req;
  private final HttpServletResponse rsp;
  private final AuthResult authResult;

  @VisibleForTesting
  public RequestModule(HttpServletRequest req, HttpServletResponse rsp) {
    this(req, rsp, AuthResult.NOT_AUTHENTICATED);
  }

  public RequestModule(
      HttpServletRequest req, HttpServletResponse rsp, AuthResult authResult) {
    this.req = req;
    this.rsp = rsp;
    this.authResult = authResult;
  }

  @Provides
  @Parameter(RequestParameters.PARAM_TLD)
  static String provideTld(HttpServletRequest req) {
    return assertTldExists(extractRequiredParameter(req, RequestParameters.PARAM_TLD));
  }

  @Provides
  @Parameter(RequestParameters.PARAM_TLDS)
  static ImmutableSet<String> provideTlds(HttpServletRequest req) {
    ImmutableSet<String> tlds = extractSetOfParameters(req, RequestParameters.PARAM_TLDS);
    assertTldsExist(tlds);
    return tlds;
  }

  @Provides
  @Parameter(RequestParameters.PARAM_DRY_RUN)
  static boolean provideDryRun(HttpServletRequest req) {
    return extractBooleanParameter(req, PARAM_DRY_RUN);
  }

  @Provides
  @Parameter(PARAM_BATCH_SIZE)
  static Optional<Integer> provideBatchSize(HttpServletRequest req) {
    return extractOptionalIntParameter(req, PARAM_BATCH_SIZE);
  }

  @Provides
  static Response provideResponse(ResponseImpl response) {
    return response;
  }

  @Provides
  HttpSession provideHttpSession() {
    return req.getSession();
  }

  @Provides
  HttpServletRequest provideHttpServletRequest() {
    return req;
  }

  @Provides
  HttpServletResponse provideHttpServletResponse() {
    return rsp;
  }

  @Provides
  AuthResult provideAuthResult() {
    return authResult;
  }

  @Provides
  @RequestUrl
  static String provideRequestUrl(HttpServletRequest req) {
    String url = req.getRequestURL().toString();
    return url.startsWith("https") ? url : url.replaceFirst("http", "https");
  }

  @Provides
  @RequestPath
  static String provideRequestPath(HttpServletRequest req) {
    return req.getRequestURI();
  }

  /**
   * Returns the part of this request's URL that calls the servlet.
   *
   * <p>This includes the path to the servlet, but does not include any extra path information or a
   * query string.
   */
  @Provides
  @RequestServerName
  static String provideServerName(HttpServletRequest req) {
    return req.getServerName();
  }

  @Provides
  @RequestMethod
  static Action.Method provideRequestMethod(HttpServletRequest req) {
    return Action.Method.valueOf(req.getMethod());
  }

  @Provides
  @Header("Content-Type")
  static MediaType provideContentType(HttpServletRequest req) {
    try {
      return MediaType.parse(req.getContentType());
    } catch (IllegalArgumentException | NullPointerException e) {
      throw new UnsupportedMediaTypeException("Bad Content-Type header", e);
    }
  }

  /**
   * Decodes the raw HTTP request payload bytes as a string using the request character encoding (or
   * UTF-8 if unspecified).
   *
   * <p>Intentionally unscoped (do not add {@link RequestScope} or {@link jakarta.inject.Singleton})
   * because {@code RequestModule} is also installed in {@code @Singleton} test components such as
   * {@code DnsTestComponent}. Because {@link #providePayloadAsBytes} consumes the underlying
   * one-shot {@link jakarta.servlet.ServletInputStream}, each action must inject at most one
   * payload-reading binding.
   */
  @Provides
  @Payload
  public static String providePayloadAsString(
      @Payload byte[] payloadBytes, HttpServletRequest req) {
    String charsetName = req.getCharacterEncoding();
    Charset charset;
    try {
      charset = (charsetName != null) ? Charset.forName(charsetName) : UTF_8;
    } catch (IllegalArgumentException e) {
      throw new UnsupportedMediaTypeException("Unsupported charset: " + charsetName, e);
    }
    return new String(payloadBytes, charset);
  }

  /**
   * Reads the HTTP request body from {@link HttpServletRequest#getInputStream()} up to {@link
   * #MAX_PAYLOAD_BYTES}.
   *
   * <p>Intentionally unscoped (do not add {@link RequestScope} or {@link jakarta.inject.Singleton})
   * because {@code RequestModule} is also installed in {@code @Singleton} test components such as
   * {@code DnsTestComponent}.
   *
   * <p><b>Single-read invariant:</b> Jetty's {@link jakarta.servlet.ServletInputStream} is one-shot
   * and drains on the first read, returning empty bytes on subsequent reads. Never inject more than
   * one binding that depends on {@link Payload} or {@link OptionalJsonPayload} (for example, both
   * {@code @OptionalJsonPayload Optional<JsonElement>} and a {@link Parameter} provider backed by
   * {@code @OptionalJsonPayload}) in the same action; inject {@code @OptionalJsonPayload} once and
   * deserialize inside the action via {@link Gson}.
   */
  @Provides
  @Payload
  public static byte[] providePayloadAsBytes(HttpServletRequest req) {
    try {
      if (req.getContentLengthLong() > MAX_PAYLOAD_BYTES) {
        throw new PayloadTooLargeException(
            String.format(
                "Payload size %d exceeds limit of %d bytes",
                req.getContentLengthLong(), MAX_PAYLOAD_BYTES));
      }
      if (req.getInputStream() == null) {
        return new byte[0];
      }
      byte[] bytes =
          ByteStreams.toByteArray(ByteStreams.limit(req.getInputStream(), MAX_PAYLOAD_BYTES + 1));
      if (bytes.length > MAX_PAYLOAD_BYTES) {
        throw new PayloadTooLargeException("Payload exceeds maximum allowed size");
      }
      return bytes;
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  @Provides
  @Payload
  public static ByteString providePayloadAsByteString(@Payload byte[] payloadBytes) {
    return ByteString.copyFrom(payloadBytes);
  }

  @Provides
  static LockHandler provideLockHandler(LockHandlerImpl lockHandler) {
    return lockHandler;
  }

  @Provides
  @JsonPayload
  static Map<String, Object> provideJsonPayload(
      @Header("Content-Type") MediaType contentType, @Payload String payload, Gson gson) {
    if (!JSON_UTF_8.is(contentType.withCharset(UTF_8))) {
      throw new UnsupportedMediaTypeException(
          String.format("Expected %s Content-Type", JSON_UTF_8.withoutParameters()));
    }
    try {
      return checkNotNull(gson.fromJson(payload, new TypeToken<>() {}));
    } catch (JsonSyntaxException | NullPointerException e) {
      throw new BadRequestException("Malformed JSON:\n" + payload);
    }
  }

  /**
   * Provides an immutable representation of the servlet request parameters.
   *
   * <p>This performs a shallow copy of the {@code Map<String, String[]>} data structure from the
   * servlets API, each time this is provided. This is almost certainly less expensive than the
   * thread synchronization expense of {@link jakarta.inject.Singleton @Singleton}.
   *
   * <p><b>Note:</b> If a parameter is specified without a value, e.g. {@code /foo?lol} then an
   * empty string value is assumed, since Guava's multimap doesn't permit {@code null} mappings.
   *
   * @see HttpServletRequest#getParameterMap()
   */
  @Provides
  @ParameterMap
  static ImmutableListMultimap<String, String> provideParameterMap(HttpServletRequest req) {
    ImmutableListMultimap.Builder<String, String> params = new ImmutableListMultimap.Builder<>();
    @SuppressWarnings("unchecked")  // Safe by specification.
    Map<String, String[]> original = req.getParameterMap();
    for (Map.Entry<String, String[]> param : original.entrySet()) {
      if (param.getValue().length == 0) {
        params.put(param.getKey(), "");
      } else {
        params.putAll(param.getKey(), param.getValue());
      }
    }
    return params.build();
  }

  @Provides
  @Header(CLOUD_TASKS_RETRY_HEADER)
  static int provideCloudTasksRetryCount(HttpServletRequest req) {
    return Integer.parseInt(extractRequiredHeader(req, CLOUD_TASKS_RETRY_HEADER));
  }

  /**
   * Parses the HTTP request body as an optional {@link JsonElement}.
   *
   * <p>Intentionally unscoped (see {@link #providePayloadAsBytes}) because {@code RequestModule} is
   * also installed in {@code @Singleton} test components such as {@code DnsTestComponent}. Do not
   * inject both {@code @OptionalJsonPayload} and a {@link Parameter} entity derived from
   * {@code @OptionalJsonPayload} in the same action; the first read drains {@link
   * jakarta.servlet.ServletInputStream} and leaves the second binding {@link Optional#empty()}.
   */
  @Provides
  @OptionalJsonPayload
  public static Optional<JsonElement> provideJsonBody(@Payload String payloadString, Gson gson) {
    if (payloadString.isEmpty()) {
      return Optional.empty();
    }
    return Optional.ofNullable(gson.fromJson(payloadString, JsonElement.class));
  }
}
