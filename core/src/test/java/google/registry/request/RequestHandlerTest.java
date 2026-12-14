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

import static com.google.common.truth.Truth.assertThat;
import static google.registry.request.Action.Method.GET;
import static google.registry.request.Action.Method.POST;
import static google.registry.request.auth.Auth.AUTH_ADMIN;
import static google.registry.request.auth.Auth.AUTH_PUBLIC;
import static google.registry.request.auth.AuthResult.NOT_AUTHENTICATED;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.common.testing.NullPointerTester;
import google.registry.model.console.User;
import google.registry.model.console.UserRoles;
import google.registry.request.HttpException.BadRequestException;
import google.registry.request.HttpException.NoContentException;
import google.registry.request.HttpException.NotModifiedException;
import google.registry.request.HttpException.ServiceUnavailableException;
import google.registry.request.auth.AuthResult;
import google.registry.request.auth.AuthSettings.AuthLevel;
import google.registry.request.auth.RequestAuthenticator;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link RequestHandler}. */
public final class RequestHandlerTest {

  @Action(
      service = Action.Service.FRONTEND,
      path = "/bumblebee",
      method = {GET, POST},
      isPrefix = true,
      auth = AUTH_PUBLIC)
  public static class BumblebeeTask implements Runnable {
    @Override
    public void run() {}
  }

  @Action(
      service = Action.Service.FRONTEND,
      path = "/sloth",
      method = POST,
      automaticallyPrintOk = true,
      auth = AUTH_PUBLIC)
  public static class SlothTask implements Runnable {
    @Override
    public void run() {}
  }

  @Action(
      service = Action.Service.FRONTEND,
      path = "/safe-sloth",
      method = {GET, POST},
      auth = AUTH_PUBLIC)
  public static class SafeSlothTask implements Runnable {
    @Override
    public void run() {}
  }

  @Action(service = Action.Service.FRONTEND, path = "/fail", auth = AUTH_PUBLIC)
  public static final class FailTask implements Runnable {
    @Override
    public void run() {
      throw new ServiceUnavailableException("Set sail for fail");
    }
  }

  @Action(service = Action.Service.FRONTEND, path = "/failAtConstruction", auth = AUTH_PUBLIC)
  public static final class FailAtConstructionTask implements Runnable {
    FailAtConstructionTask() {
      throw new ServiceUnavailableException("Fail at construction");
    }

    @Override
    public void run() {
      throw new AssertionError("should not get here");
    }
  }

  class AuthBase implements Runnable {
    private final AuthResult authResult;

    AuthBase(AuthResult authResult) {
      this.authResult = authResult;
    }

    @Override
    public void run() {
      providedAuthResult = authResult;
    }
  }

  @Action(service = Action.Service.FRONTEND, path = "/auth/none", auth = AUTH_PUBLIC, method = GET)
  public class AuthNoneAction extends AuthBase {
    AuthNoneAction(AuthResult authResult) {
      super(authResult);
    }
  }

  @Action(
      service = Action.Service.FRONTEND,
      path = "/auth/adminUser",
      auth = AUTH_ADMIN,
      method = GET)
  public class AuthAdminUserAction extends AuthBase {
    AuthAdminUserAction(AuthResult authResult) {
      super(authResult);
    }
  }

  public class Component {

    private RequestModule requestModule = null;

    public RequestModule getRequestModule() {
      return requestModule;
    }

    public void setRequestModule(RequestModule requestModule) {
      this.requestModule = requestModule;
    }

    public BumblebeeTask bumblebeeTask() {
      return bumblebeeTask;
    }

    public SlothTask slothTask() {
      return slothTask;
    }

    public SafeSlothTask safeSlothTask() {
      return safeSlothTask;
    }

    public FailTask failTask() {
      return new FailTask();
    }

    public FailAtConstructionTask failAtConstructionTask() {
      return new FailAtConstructionTask();
    }

    public AuthNoneAction authNoneAction() {
      return new AuthNoneAction(component.getRequestModule().provideAuthResult());
    }

    public AuthAdminUserAction authAdminUserAction() {
      return new AuthAdminUserAction(component.getRequestModule().provideAuthResult());
    }
  }

  /** Fake Builder for the fake component above to satisfy RequestHandler expectations. */
  public abstract class Builder implements RequestComponentBuilder<Component> {
    @Override
    public Builder requestModule(RequestModule requestModule) {
      component.setRequestModule(requestModule);
      return this;
    }
  }

  private final HttpServletRequest req = mock(HttpServletRequest.class);
  private final HttpServletResponse rsp = mock(HttpServletResponse.class);
  private final BumblebeeTask bumblebeeTask = mock(BumblebeeTask.class);
  private final SlothTask slothTask = mock(SlothTask.class);
  private final SafeSlothTask safeSlothTask = mock(SafeSlothTask.class);
  private final RequestAuthenticator requestAuthenticator = mock(RequestAuthenticator.class);
  private final RequestMetrics requestMetrics = mock(RequestMetrics.class);

  private final Component component = new Component();
  private final StringWriter httpOutput = new StringWriter();
  private RequestHandler<Component> handler;
  private AuthResult providedAuthResult = null;
  private final User testUser =
      new User.Builder()
          .setEmailAddress("test@example.com")
          .setUserRoles(new UserRoles.Builder().setIsAdmin(true).build())
          .build();

  @BeforeEach
  void beforeEach() throws Exception {
    // Initialize here, not inline, so that we pick up the mocked UserService.
    handler =
        RequestHandler.create(
            Component.class,
            () ->
                new Builder() {
                  @Override
                  public Component build() {
                    // Use a fake Builder that returns the single component instance using the mocks
                    return component;
                  }
                },
            requestAuthenticator);
    when(req.getServerName()).thenReturn("frontend.registry.test");
    when(rsp.getWriter()).thenReturn(new PrintWriter(httpOutput));
    handler.requestMetrics = requestMetrics;
  }

  @AfterEach
  void afterEach() {
    verifyNoMoreInteractions(rsp, bumblebeeTask, slothTask, safeSlothTask, requestMetrics);
  }

  private void assertMetric(
      String path, Action.Method method, AuthLevel authLevel, boolean success, int status) {
    verify(rsp).getStatus();
    verify(requestMetrics)
        .record(any(), eq(path), eq(method), eq(authLevel), eq(success), eq(status));
  }

  @Test
  void testHandleRequest_normalRequest_works() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/bumblebee");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(bumblebeeTask).run();
    assertMetric("/bumblebee", GET, AuthLevel.NONE, true, 200);
  }

  @Test
  void testHandleRequest_multipleMethodMappings_works() throws Exception {
    when(req.getMethod()).thenReturn("POST");
    when(req.getRequestURI()).thenReturn("/bumblebee");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(bumblebeeTask).run();
    assertMetric("/bumblebee", POST, AuthLevel.NONE, true, 200);
  }

  @Test
  void testHandleRequest_prefixEnabled_subpathsWork() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/bumblebee/hive");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(bumblebeeTask).run();
    assertMetric("/bumblebee/hive", GET, AuthLevel.NONE, true, 200);
  }

  @Test
  void testHandleRequest_taskHasAutoPrintOk_printsOk() throws Exception {
    when(req.getMethod()).thenReturn("POST");
    when(req.getRequestURI()).thenReturn("/sloth");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(slothTask).run();
    verify(rsp).setContentType("text/plain; charset=utf-8");
    verify(rsp).getWriter();
    assertThat(httpOutput.toString()).isEqualTo("OK\n");
    assertMetric("/sloth", POST, AuthLevel.NONE, true, 200);
  }

  @Test
  void testHandleRequest_prefixDisabled_subpathsReturn404NotFound() throws Exception {
    when(req.getMethod()).thenReturn("POST");
    when(req.getRequestURI()).thenReturn("/sloth/nest");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(rsp).sendError(404);
  }

  @Test
  void testHandleRequest_taskThrowsHttpException_getsHandledByHandler() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/fail");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(rsp).sendError(503, "Set sail for fail");
    assertMetric("/fail", GET, AuthLevel.NONE, false, 503);
  }

  /** Test for a regression of the issue in b/21377705. */
  @Test
  void testHandleRequest_taskThrowsHttpException_atConstructionTime_getsHandledByHandler()
      throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/failAtConstruction");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(rsp).sendError(503, "Fail at construction");
    assertMetric("/failAtConstruction", GET, AuthLevel.NONE, false, 503);
  }

  @Test
  void testHandleRequest_notFound_returns404NotFound() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/bogus");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(rsp).sendError(404);
  }

  @Test
  void testHandleRequest_methodNotAllowed_returns405MethodNotAllowed() throws Exception {
    when(req.getMethod()).thenReturn("POST");
    when(req.getRequestURI()).thenReturn("/fail");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(rsp).sendError(405);
  }

  @Test
  void testHandleRequest_insaneMethod_returns405MethodNotAllowed() throws Exception {
    when(req.getMethod()).thenReturn("FIREAWAY");
    when(req.getRequestURI()).thenReturn("/fail");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(rsp).sendError(405);
  }

  /**
   * @see <a href="http://www.w3.org/Protocols/rfc2616/rfc2616-sec5.html#sec5.1.1">RFC2616 -
   *     HTTP/1.1 - Method</a>
   */
  @Test
  void testHandleRequest_lowercaseMethod_notRecognized() throws Exception {
    when(req.getMethod()).thenReturn("get");
    when(req.getRequestURI()).thenReturn("/bumblebee");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(rsp).sendError(405);
  }

  @SuppressWarnings("UnstableApiUsage")
  @Test
  void testNullness() {
    NullPointerTester tester = new NullPointerTester();
    tester.setDefault(Class.class, Component.class);
    tester.setDefault(RequestAuthenticator.class, requestAuthenticator);
    tester.testAllPublicStaticMethods(RequestHandler.class);
    tester.testAllPublicInstanceMethods(handler);
  }

  @Test
  void testXsrfProtection_validTokenProvided_runsAction() throws Exception {
    when(req.getMethod()).thenReturn("POST");
    when(req.getRequestURI()).thenReturn("/safe-sloth");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(safeSlothTask).run();
    assertMetric("/safe-sloth", POST, AuthLevel.NONE, true, 200);
  }

  @Test
  void testXsrfProtection_GETMethodWithoutToken_doesntCheckToken() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/safe-sloth");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    verify(safeSlothTask).run();
    assertMetric("/safe-sloth", GET, AuthLevel.NONE, true, 200);
  }

  @Test
  void testNoAuthNeeded_success() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/auth/none");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));

    handler.handleRequest(req, rsp);

    assertThat(providedAuthResult).isNotNull();
    assertThat(providedAuthResult.authLevel()).isEqualTo(AuthLevel.NONE);
    assertThat(providedAuthResult.user()).isEmpty();
    assertMetric("/auth/none", GET, AuthLevel.NONE, true, 200);
  }

  @Test
  void testAuthNeeded_failure() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/auth/adminUser");
    when(requestAuthenticator.authorize(AUTH_ADMIN.authSettings(), req))
        .thenReturn(Optional.empty());

    handler.handleRequest(req, rsp);

    verify(rsp).sendError(403, "Not authorized");
    assertThat(providedAuthResult).isNull();
  }

  @Test
  void testAuthNeeded_success() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/auth/adminUser");
    when(requestAuthenticator.authorize(AUTH_ADMIN.authSettings(), req))
        .thenReturn(Optional.of(AuthResult.createUser(testUser)));

    handler.handleRequest(req, rsp);

    assertThat(providedAuthResult).isNotNull();
    assertThat(providedAuthResult.authLevel()).isEqualTo(AuthLevel.USER);
    assertThat(providedAuthResult.user()).isPresent();
    assertThat(providedAuthResult.user()).hasValue(testUser);
    assertMetric("/auth/adminUser", GET, AuthLevel.USER, true, 200);
  }

  @Test
  void testHandleRequest_actionSetsCustomStatus_recordsResponseStatus() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/bumblebee");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));
    when(rsp.getStatus()).thenReturn(404);

    handler.handleRequest(req, rsp);

    verify(bumblebeeTask).run();
    assertMetric("/bumblebee", GET, AuthLevel.NONE, true, 404);
  }

  @Test
  void testHandleRequest_taskThrowsRuntimeException_records500Status() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/bumblebee");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));
    doThrow(new RuntimeException("boom")).when(bumblebeeTask).run();

    handler.handleRequest(req, rsp);

    verify(bumblebeeTask).run();
    verify(rsp).setStatus(500);
    verify(rsp).getWriter();
    assertThat(httpOutput.toString()).isEqualTo("Internal server error, please try again later");
    assertMetric("/bumblebee", GET, AuthLevel.NONE, false, 500);
  }

  @Test
  void testHandleRequest_taskThrowsNoContentException_recordsSuccess() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/bumblebee");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));
    doThrow(new NoContentException("Nothing to do")).when(bumblebeeTask).run();

    handler.handleRequest(req, rsp);

    verify(bumblebeeTask).run();
    verify(rsp).setStatus(204);
    assertMetric("/bumblebee", GET, AuthLevel.NONE, true, 204);
  }

  @Test
  void testHandleRequest_taskThrowsNotModifiedException_recordsSuccess() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/bumblebee");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));
    doThrow(new NotModifiedException()).when(bumblebeeTask).run();

    handler.handleRequest(req, rsp);

    verify(bumblebeeTask).run();
    verify(rsp).setStatus(304);
    assertMetric("/bumblebee", GET, AuthLevel.NONE, true, 304);
  }

  @Test
  void testHandleRequest_taskThrowsBadRequestException_recordsFailure() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/bumblebee");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));
    doThrow(new BadRequestException("Bad input")).when(bumblebeeTask).run();

    handler.handleRequest(req, rsp);

    verify(bumblebeeTask).run();
    verify(rsp).sendError(400, "Bad input");
    assertMetric("/bumblebee", GET, AuthLevel.NONE, false, 400);
  }

  @Test
  void testHandleRequest_actionSets500Status_recordsFailure() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/bumblebee");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));
    when(rsp.getStatus()).thenReturn(500);

    handler.handleRequest(req, rsp);

    verify(bumblebeeTask).run();
    assertMetric("/bumblebee", GET, AuthLevel.NONE, false, 500);
  }

  @Test
  void testHandleRequest_actionSets501Status_recordsSuccess() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/bumblebee");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));
    when(rsp.getStatus()).thenReturn(501);

    handler.handleRequest(req, rsp);

    verify(bumblebeeTask).run();
    assertMetric("/bumblebee", GET, AuthLevel.NONE, true, 501);
  }

  @Test
  void testHandleRequest_taskThrowsError_recordsFailure() throws Exception {
    when(req.getMethod()).thenReturn("GET");
    when(req.getRequestURI()).thenReturn("/bumblebee");
    when(requestAuthenticator.authorize(AUTH_PUBLIC.authSettings(), req))
        .thenReturn(Optional.of(NOT_AUTHENTICATED));
    doThrow(new NoClassDefFoundError("Could not initialize class Foo")).when(bumblebeeTask).run();

    assertThrows(NoClassDefFoundError.class, () -> handler.handleRequest(req, rsp));

    verify(bumblebeeTask).run();
    // The Error propagates to the servlet container, which is what turns it into a 500, so the
    // status recorded here is still the response's default.
    assertMetric("/bumblebee", GET, AuthLevel.NONE, false, 200);
  }
}
