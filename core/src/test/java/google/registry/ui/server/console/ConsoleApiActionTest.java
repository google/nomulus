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

package google.registry.ui.server.console;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.request.Action.Method.GET;
import static google.registry.testing.LogsSubject.assertAboutLogs;
import static jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static jakarta.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
import static org.mockito.Mockito.when;

import com.google.common.testing.TestLogHandler;
import google.registry.model.console.User;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Tests for the error handling in {@link ConsoleApiAction#run()}. */
class ConsoleApiActionTest extends ConsoleActionBaseTestCase {

  private final TestLogHandler logHandler = new TestLogHandler();
  private final Logger loggerToIntercept =
      Logger.getLogger(ConsoleApiAction.class.getCanonicalName());

  @BeforeEach
  void beforeEach() {
    loggerToIntercept.addHandler(logHandler);
    when(consoleApiParams.request().getMethod()).thenReturn(GET.toString());
  }

  @AfterEach
  void afterEach() {
    loggerToIntercept.removeHandler(logHandler);
  }

  @Test
  void testRun_unexpectedException_logsSevereAndReturns500() {
    IllegalStateException exception = new IllegalStateException("Something broke");

    new ThrowingConsoleAction(consoleApiParams, exception).run();

    assertThat(response.getStatus()).isEqualTo(SC_INTERNAL_SERVER_ERROR);
    assertThat(response.getPayload()).isEqualTo("Something broke");
    assertAboutLogs()
        .that(logHandler)
        .hasLogAtLevelWithMessage(Level.SEVERE, "Internal server error");
    assertAboutLogs().that(logHandler).hasSevereLogWithCause(exception);
    assertAboutLogs().that(logHandler).hasNoLogsAtLevel(Level.WARNING);
  }

  @Test
  void testRun_badRequest_logsWarningAndReturns400() {
    new ThrowingConsoleAction(consoleApiParams, new IllegalArgumentException("Invalid input"))
        .run();

    assertThat(response.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(response.getPayload()).isEqualTo("Invalid input");
    assertAboutLogs().that(logHandler).hasLogAtLevelWithMessage(Level.WARNING, "Error in request");
    assertAboutLogs().that(logHandler).hasNoLogsAtLevel(Level.SEVERE);
  }

  /** A {@link ConsoleApiAction} whose GET handler throws the given exception. */
  private static final class ThrowingConsoleAction extends ConsoleApiAction {

    private final RuntimeException exception;

    ThrowingConsoleAction(ConsoleApiParams consoleApiParams, RuntimeException exception) {
      super(consoleApiParams);
      this.exception = exception;
    }

    @Override
    protected void getHandler(User user) {
      throw exception;
    }
  }
}
