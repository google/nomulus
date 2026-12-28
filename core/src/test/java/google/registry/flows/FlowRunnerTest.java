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

package google.registry.flows;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.newDomain;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.EppExceptionSubject.assertAboutEppExceptions;
import static google.registry.testing.TestDataHelper.loadFile;
import static google.registry.testing.TestLogHandlerUtils.findFirstLogMessageByPrefix;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.net.InetAddresses;
import com.google.common.testing.TestLogHandler;
import google.registry.flows.certs.CertificateChecker;
import google.registry.flows.domain.DomainCreateFlow;
import google.registry.flows.exceptions.ResourceCreateContentionException;
import google.registry.flows.quota.FlowQuotaManager;
import google.registry.flows.quota.FlowQuotaManager.TooManyRequestsException;
import google.registry.model.domain.Domain;
import google.registry.model.eppcommon.Trid;
import google.registry.model.eppinput.EppInput;
import google.registry.model.eppoutput.EppOutput.ResponseOrGreeting;
import google.registry.model.eppoutput.EppResponse;
import google.registry.monitoring.whitebox.EppMetric;
import google.registry.persistence.PersistenceModule.TransactionIsolationLevel;
import google.registry.persistence.transaction.DatabaseException;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.quota.NoopQuotaManager;
import google.registry.quota.QuotaManager;
import google.registry.testing.FakeClock;
import google.registry.testing.FakeHttpSession;
import google.registry.util.JdkLoggerConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Unit tests for {@link FlowRunner}. */
class FlowRunnerTest {

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().buildIntegrationTestExtension();

  private final FlowRunner flowRunner = new FlowRunner();
  private final EppMetric.Builder eppMetricBuilder = EppMetric.builderForRequest(new FakeClock());

  private final TestLogHandler handler = new TestLogHandler();

  protected final FakeClock clock = new FakeClock();

  private final CertificateChecker certificateChecker =
      new CertificateChecker(
          ImmutableSortedMap.of(START_INSTANT, 825, Instant.parse("2020-09-01T00:00:00Z"), 398),
          30,
          15,
          2048,
          ImmutableSet.of("secp256r1", "secp384r1"),
          clock);

  static class TestCommandFlow implements Flow {
    @Override
    public ResponseOrGreeting run() {
      return mock(EppResponse.class);
    }
  }

  static class TestTransactionalFlow implements TransactionalFlow {
    private final Optional<TransactionIsolationLevel> isolationLevel;

    TestTransactionalFlow(Optional<TransactionIsolationLevel> isolationLevel) {
      this.isolationLevel = isolationLevel;
    }

    @Override
    public ResponseOrGreeting run() {
      assertThat(tm().getCurrentTransactionIsolationLevel())
          .isEqualTo(isolationLevel.orElse(tm().getDefaultTransactionIsolationLevel()));
      return mock(EppResponse.class);
    }
  }

  @BeforeEach
  void beforeEach() {
    JdkLoggerConfig.getConfig(FlowRunner.class).addHandler(handler);
    flowRunner.registrarId = "TheRegistrar";
    flowRunner.credentials = new PasswordOnlyTransportCredentials();
    flowRunner.eppRequestSource = EppRequestSource.UNIT_TEST;
    flowRunner.flowProvider = TestCommandFlow::new;
    flowRunner.flowClass = TestCommandFlow.class;
    flowRunner.inputXmlBytes = "<xml/>".getBytes(UTF_8);
    flowRunner.isDryRun = false;
    flowRunner.isSuperuser = false;
    flowRunner.isTransactional = false;
    flowRunner.isolationLevelOverride = Optional.empty();
    flowRunner.sessionMetadata =
        new StatelessRequestSessionMetadata("TheRegistrar", ImmutableSet.of());
    flowRunner.trid = Trid.create("client-123", "server-456");
    flowRunner.flowReporter = mock(FlowReporter.class);
    flowRunner.jpaTransactionManager = tm();
    flowRunner.eppInput = mock(EppInput.class);
    flowRunner.flowQuotaManager =
        new FlowQuotaManager(new NoopQuotaManager(), 3, Duration.ofSeconds(10));
  }

  @Test
  void testRun_nonTransactionalCommand_setsCommandNameOnMetric() throws Exception {
    flowRunner.run(eppMetricBuilder);
    assertThat(eppMetricBuilder.build().getCommandName()).hasValue("TestCommand");
  }

  @Test
  void testRun_transactionalCommand_setsCommandNameOnMetric() throws Exception {
    flowRunner.isTransactional = true;
    flowRunner.flowClass = TestTransactionalFlow.class;
    flowRunner.flowProvider = () -> new TestTransactionalFlow(Optional.empty());
    flowRunner.run(eppMetricBuilder);
    assertThat(eppMetricBuilder.build().getCommandName()).hasValue("TestTransactional");
  }

  @Test
  void testRun_transactionalCommand_isolationLevelOverride() throws Exception {
    flowRunner.isTransactional = true;
    flowRunner.isolationLevelOverride =
        Optional.of(TransactionIsolationLevel.TRANSACTION_READ_UNCOMMITTED);
    flowRunner.flowClass = TestTransactionalFlow.class;
    flowRunner.flowProvider = () -> new TestTransactionalFlow(flowRunner.isolationLevelOverride);
    flowRunner.run(eppMetricBuilder);
    assertThat(eppMetricBuilder.build().getCommandName()).hasValue("TestTransactional");
  }

  @Test
  void testRun_callsFlowReporterOnce() throws Exception {
    flowRunner.run(eppMetricBuilder);
    verify(flowRunner.flowReporter).recordToLogs();
  }

  @Test
  void testRun_dryRun_doesNotCallFlowReporter() throws Exception {
    flowRunner.isDryRun = true;
    flowRunner.run(eppMetricBuilder);
    verify(flowRunner.flowReporter, never()).recordToLogs();
  }

  @Test
  void testRun_loggingStatement_basic() throws Exception {
    flowRunner.run(eppMetricBuilder);
    assertThat(Splitter.on("\n\t").split(findFirstLogMessageByPrefix(handler, "EPP Command\n\t")))
        .containsExactly(
            "server-456",
            "TheRegistrar",
            "StatelessRequestSessionMetadata"
                + "{clientId=TheRegistrar, failedLoginAttempts=0, serviceExtensionUris=}",
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>",
            "<xml/>",
            "", // Extra newline at the end of the XML.
            "PasswordOnlyTransportCredentials{}",
            "UNIT_TEST",
            "LIVE",
            "NORMAL")
        .inOrder();
  }

  @Test
  void testRun_loggingStatement_httpSessionMetadata() throws Exception {
    flowRunner.sessionMetadata = new HttpSessionMetadata(new FakeHttpSession());
    flowRunner.sessionMetadata.setRegistrarId("TheRegistrar");
    flowRunner.run(eppMetricBuilder);
    assertThat(Splitter.on("\n\t").split(findFirstLogMessageByPrefix(handler, "EPP Command\n\t")))
        .contains(
            "HttpSessionMetadata"
                + "{clientId=TheRegistrar, failedLoginAttempts=0, serviceExtensionUris=}");
  }

  @Test
  void testRun_loggingStatement_tlsCredentials() throws Exception {
    flowRunner.credentials =
        new TlsCredentials(
            true,
            Optional.of("abc123def"),
            false,
            ImmutableSet.of(),
            Optional.of(InetAddresses.forString("127.0.0.1")),
            certificateChecker,
            clock);
    flowRunner.run(eppMetricBuilder);
    assertThat(Splitter.on("\n\t").split(findFirstLogMessageByPrefix(handler, "EPP Command\n\t")))
        .contains("TlsCredentials{clientCertificateHash=abc123def," + " clientAddress=/127.0.0.1}");
  }

  @Test
  void testRun_loggingStatement_dryRun() throws Exception {
    flowRunner.isDryRun = true;
    flowRunner.run(eppMetricBuilder);
    assertThat(Splitter.on("\n\t").split(findFirstLogMessageByPrefix(handler, "EPP Command\n\t")))
        .contains("DRY_RUN");
  }

  @Test
  void testRun_loggingStatement_superuser() throws Exception {
    flowRunner.isSuperuser = true;
    flowRunner.run(eppMetricBuilder);
    assertThat(Splitter.on("\n\t").split(findFirstLogMessageByPrefix(handler, "EPP Command\n\t")))
        .contains("SUPERUSER");
  }

  @Test
  void testRun_loggingStatement_complexEppInput() throws Exception {
    String domainCreateXml = loadFile(getClass(), "domain_create_prettyprinted.xml");
    String sanitizedDomainCreateXml = domainCreateXml.replace("2fooBAR", "*******");
    flowRunner.inputXmlBytes = domainCreateXml.getBytes(UTF_8);
    flowRunner.run(eppMetricBuilder);
    String logMessage = findFirstLogMessageByPrefix(handler, "EPP Command\n\t");
    List<String> lines = Splitter.on("\n\t").splitToList(logMessage);
    assertWithMessage("number of lines in log message").that(lines.size()).isAtLeast(9);
    String xml = Joiner.on('\n').join(lines.subList(3, lines.size() - 4));
    assertThat(xml).isEqualTo(sanitizedDomainCreateXml);
  }

  @Test
  void testRun_quotaExceeded_throwsException() {
    flowRunner.flowClass = DomainCreateFlow.class;
    when(flowRunner.eppInput.getSingleTargetId()).thenReturn(Optional.of("example.tld"));
    QuotaManager mockQuotaManager = mock(QuotaManager.class);
    when(mockQuotaManager.acquireQuota(
            eq("TheRegistrar:example.tld"), anyInt(), any(Duration.class)))
        .thenReturn(false);
    flowRunner.flowQuotaManager = new FlowQuotaManager(mockQuotaManager, 3, Duration.ofSeconds(10));
    assertAboutEppExceptions()
        .that(assertThrows(TooManyRequestsException.class, () -> flowRunner.run(eppMetricBuilder)))
        .marshalsToXml();
  }

  @Test
  void testRun_quotaAvailable_succeeds() throws Exception {
    flowRunner.flowClass = DomainCreateFlow.class;
    when(flowRunner.eppInput.getSingleTargetId()).thenReturn(Optional.of("example.tld"));
    QuotaManager mockQuotaManager = mock(QuotaManager.class);
    when(mockQuotaManager.acquireQuota(
            eq("TheRegistrar:example.tld"), anyInt(), any(Duration.class)))
        .thenReturn(true);
    flowRunner.flowQuotaManager = new FlowQuotaManager(mockQuotaManager, 3, Duration.ofSeconds(10));
    flowRunner.run(eppMetricBuilder);
    verify(mockQuotaManager).acquireQuota("TheRegistrar:example.tld", 3, Duration.ofSeconds(10));
  }

  @Test
  void testRun_domainCreateDuplicateActiveIndexViolation_throwsResourceCreateContentionException() {
    createTld("tld");
    persistActiveDomain("example.tld");
    flowRunner.isTransactional = true;
    flowRunner.flowClass = DomainCreateFlow.class;
    when(flowRunner.eppInput.getSingleTargetId()).thenReturn(Optional.of("example.tld"));
    flowRunner.flowProvider =
        () ->
            (TransactionalFlow)
                () -> {
                  tm().insert(newDomain("example.tld"));
                  return mock(EppResponse.class);
                };
    ResourceCreateContentionException thrown =
        assertThrows(
            ResourceCreateContentionException.class, () -> flowRunner.run(eppMetricBuilder));
    assertAboutEppExceptions()
        .that(thrown)
        .marshalsToXml()
        .and()
        .hasMessage("Object with given ID (example.tld) already exists");
  }

  @Test
  void testRun_domainCreateOtherUniqueConstraintViolation_rethrowsDatabaseException() {
    createTld("tld");
    Domain existing = persistActiveDomain("example.tld");
    flowRunner.isTransactional = true;
    flowRunner.flowClass = DomainCreateFlow.class;
    when(flowRunner.eppInput.getSingleTargetId()).thenReturn(Optional.of("other.tld"));
    flowRunner.flowProvider =
        () ->
            (TransactionalFlow)
                () -> {
                  tm().insert(newDomain("other.tld", existing.getRepoId()));
                  return mock(EppResponse.class);
                };
    assertThrows(DatabaseException.class, () -> flowRunner.run(eppMetricBuilder));
  }

  @Test
  void testRun_nonDomainCreateDuplicateActiveIndexViolation_rethrowsDatabaseException() {
    createTld("tld");
    persistActiveDomain("example.tld");
    flowRunner.isTransactional = true;
    flowRunner.flowClass = TestTransactionalFlow.class;
    when(flowRunner.eppInput.getSingleTargetId()).thenReturn(Optional.of("example.tld"));
    flowRunner.flowProvider =
        () ->
            (TransactionalFlow)
                () -> {
                  tm().insert(newDomain("example.tld"));
                  return mock(EppResponse.class);
                };
    assertThrows(DatabaseException.class, () -> flowRunner.run(eppMetricBuilder));
  }
}
