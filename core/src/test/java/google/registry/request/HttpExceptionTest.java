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

package google.registry.request;

import static google.registry.testing.LogsSubject.assertAboutLogs;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.google.common.testing.TestLogHandler;
import google.registry.request.HttpException.BadRequestException;
import google.registry.request.HttpException.InternalServerErrorException;
import google.registry.request.HttpException.NoContentException;
import google.registry.request.HttpException.NotModifiedException;
import jakarta.servlet.http.HttpServletResponse;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link HttpException}. */
class HttpExceptionTest {

  private final HttpServletResponse rsp = mock(HttpServletResponse.class);
  private final TestLogHandler logHandler = new TestLogHandler();
  private final Logger loggerToIntercept = Logger.getLogger(HttpException.class.getCanonicalName());

  @BeforeEach
  void beforeEach() {
    loggerToIntercept.addHandler(logHandler);
  }

  @AfterEach
  void afterEach() {
    loggerToIntercept.removeHandler(logHandler);
    verifyNoMoreInteractions(rsp);
  }

  @Test
  void testSend_noContent_setsStatusWithoutSendingError() throws Exception {
    new NoContentException("Nothing to do").send(rsp);

    verify(rsp).setStatus(204);
  }

  @Test
  void testSend_notModified_setsStatusWithoutSendingError() throws Exception {
    new NotModifiedException().send(rsp);

    verify(rsp).setStatus(304);
  }

  @Test
  void testSend_badRequest_sendsEscapedErrorMessage() throws Exception {
    new BadRequestException("<b>bad</b>").send(rsp);

    verify(rsp).sendError(400, "&lt;b&gt;bad&lt;/b&gt;");
  }

  @Test
  void testSend_internalServerErrorWithCause_logsAtSevere() throws Exception {
    IllegalStateException cause = new IllegalStateException("Database unavailable");

    new InternalServerErrorException("Failed to load data", cause).send(rsp);

    verify(rsp).sendError(500, "Failed to load data");
    assertAboutLogs().that(logHandler).hasSevereLogWithCause(cause);
  }
}
