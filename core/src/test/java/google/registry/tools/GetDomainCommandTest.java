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

import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.eppcommon.StatusValue.SERVER_HOLD;
import static google.registry.model.eppcommon.StatusValue.SERVER_UPDATE_PROHIBITED;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.persistActiveDomain;
import static google.registry.testing.DatabaseHelper.persistDeletedDomain;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.testing.SqlHelper.saveRegistryLock;
import static google.registry.util.DateTimeUtils.minusDays;
import static google.registry.util.DateTimeUtils.plusDays;
import static google.registry.util.DateTimeUtils.plusMonths;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.beust.jcommander.ParameterException;
import com.google.common.collect.ImmutableList;
import google.registry.model.domain.Domain;
import google.registry.model.domain.DomainAdminServerStatus;
import google.registry.model.domain.DomainAdminServerStatusDao;
import google.registry.model.domain.DomainAuthInfo;
import google.registry.model.domain.RegistryLock;
import google.registry.model.eppcommon.AuthInfo.PasswordAuth;
import google.registry.testing.DatabaseHelper;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link GetDomainCommand}. */
class GetDomainCommandTest extends CommandTestCase<GetDomainCommand> {

  @BeforeEach
  void beforeEach() {
    command.clock = fakeClock;
    createTld("tld");
  }

  @Test
  void testSuccess() throws Exception {
    persistActiveDomain("example.tld");
    runCommand("example.tld");
    assertInStdout("domainName=example.tld");
    assertInStdout("Websafe key: " + "kind:Domain" + "@sql:rO0ABXQABTItVExE");
  }

  @Test
  void testSuccess_expand() throws Exception {
    persistActiveDomain("example.tld");
    runCommand("example.tld", "--expand");
    assertInStdout("domainName=example.tld");
    assertInStdout("Websafe key: " + "kind:Domain" + "@sql:rO0ABXQABTItVExE");
    assertNotInStdout("LiveRef");
  }

  @Test
  void testSuccess_canonicalizeDomainName() throws Exception {
    createTld("xn--q9jyb4c");
    persistActiveDomain("xn--aualito-txac.xn--q9jyb4c");
    runCommand("çauçalito.みんな", "--expand");
    assertInStdout("domainName=xn--aualito-txac.xn--q9jyb4c");
  }

  @Test
  void testSuccess_multipleArguments() throws Exception {
    persistActiveDomain("example.tld");
    persistActiveDomain("example2.tld");
    runCommand("example.tld", "example2.tld");
    assertInStdout("domainName=example.tld");
    assertInStdout("domainName=example2.tld");
    assertInStdout("Websafe key: kind:Domain@sql:rO0ABXQABTItVExE");
    assertInStdout("Websafe key: kind:Domain@sql:rO0ABXQABTMtVExE");
  }

  @Test
  void testSuccess_domainDeletedInFuture() throws Exception {
    persistResource(
        DatabaseHelper.newDomain("example.tld")
            .asBuilder()
            .setDeletionTime(plusDays(fakeClock.now(), 1))
            .build());
    runCommand("example.tld", "--read_timestamp=" + plusMonths(fakeClock.now(), 1));
    assertInStdout("Domain 'example.tld' does not exist or is deleted");
  }

  @Test
  void testSuccess_deletedDomain() throws Exception {
    persistDeletedDomain("example.tld", minusDays(fakeClock.now(), 1));
    runCommand("example.tld");
    assertInStdout("Domain 'example.tld' does not exist or is deleted");
  }

  @Test
  void testSuccess_domainDoesNotExist() throws Exception {
    runCommand("something.tld");
    assertInStdout("Domain 'something.tld' does not exist or is deleted");
  }

  @Test
  void testFailure_tldDoesNotExist() throws Exception {
    runCommand("example.foo");
    assertInStdout("Domain 'example.foo' does not exist or is deleted");
  }

  @Test
  void testFailure_noDomainName() {
    assertThrows(ParameterException.class, this::runCommand);
  }

  @Test
  void testSuccess_oneDomainDoesNotExist() throws Exception {
    persistActiveDomain("example.tld");
    createTld("com");
    runCommand("example.com", "example.tld");
    assertInStdout("domainName=example.tld");
    assertInStdout("Domain 'example.com' does not exist or is deleted");
  }

  @Test
  void testSuccess_printDeletedDomain() throws Exception {
    persistDeletedDomain("example.tld", minusDays(fakeClock.now(), 1));
    runCommand("--show_deleted", "example.tld");
    assertInStdout("domainName=example.tld");
    assertInStdout("Websafe key: kind:Domain@sql:rO0ABXQABTItVExE");
  }

  @Test
  void testSuccess_printsEntireDomainHistory() throws Exception {
    persistActiveDomain("example.tld");
    persistDeletedDomain("example.tld", minusDays(fakeClock.now(), 1));
    runCommand("--show_deleted", "example.tld");
    assertInStdout("domainName=example.tld");
    // Active
    assertInStdout("Websafe key: kind:Domain@sql:rO0ABXQABTItVExE");
    // Deleted
    assertInStdout("Websafe key: kind:Domain@sql:rO0ABXQABTMtVExE");
  }

  @Test
  void testSuccess_censorsAuthcodeByDefault() throws Exception {
    persistResource(
        DatabaseHelper.newDomain("example.tld")
            .asBuilder()
            .setAuthInfo(DomainAuthInfo.create(PasswordAuth.create("secret123")))
            .build());
    runCommand("example.tld");
    assertInStdout("value=[REDACTED]");
    assertNotInStdout("secret123");
  }

  @Test
  void testSuccess_showAuthcode() throws Exception {
    persistResource(
        DatabaseHelper.newDomain("example.tld")
            .asBuilder()
            .setAuthInfo(DomainAuthInfo.create(PasswordAuth.create("secret123")))
            .build());
    runCommand("example.tld", "--show_authcode=true");
    assertInStdout("value=secret123");
    assertNotInStdout("[REDACTED]");
  }

  @Test
  void testSuccess_omitsAdminStatusesAndActiveLockWhenAbsent() throws Exception {
    persistActiveDomain("example.tld");
    runCommand("example.tld");
    assertNotInStdout("Admin server statuses:");
    assertNotInStdout("Active registry lock:");
  }

  @Test
  void testSuccess_printsAdminStatusesAndActiveLockAfterWebsafeKeyAndSanitizesNewlines()
      throws Exception {
    Instant appliedTime = Instant.parse("2026-01-15T12:00:00.000Z");
    Domain domain = persistActiveDomain("example.tld");
    tm().transact(
            () ->
                DomainAdminServerStatusDao.saveAll(
                    ImmutableList.of(
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_HOLD,
                            "admin@example.com",
                            appliedTime,
                            "Line1\r\n"
                                + "Line2\u000BLine3\u000CLine4\u0085Line5\u2028Line6\u2029Line7"),
                        DomainAdminServerStatus.create(
                            domain.getRepoId(),
                            SERVER_UPDATE_PROHIBITED,
                            null,
                            appliedTime,
                            null))));
    saveRegistryLock(
        new RegistryLock.Builder()
            .setRepoId(domain.getRepoId())
            .setDomainName("example.tld")
            .setRegistrarId("TheRegistrar")
            .setRegistryLockEmail("lock@theregistrar.com")
            .setVerificationCode("123456789ABCDEFGHJKLMNPQRSTUVWXY")
            .isSuperuser(false)
            .setLockCompletionTime(appliedTime)
            .build());

    runCommand("example.tld");

    String stdout = getStdoutAsString();
    int websafeKeyIdx = stdout.indexOf("Websafe key:");
    int adminStatusesIdx = stdout.indexOf("Admin server statuses:");
    int activeLockIdx = stdout.indexOf("Active registry lock:");
    assertThat(websafeKeyIdx).isAtLeast(0);
    assertThat(adminStatusesIdx).isGreaterThan(websafeKeyIdx);
    assertThat(activeLockIdx).isGreaterThan(adminStatusesIdx);

    String appendedSection = stdout.substring(adminStatusesIdx);
    assertThat(appendedSection)
        .contains("Admin server statuses: [SERVER_HOLD, SERVER_UPDATE_PROHIBITED]");
    assertThat(appendedSection)
        .contains(
            "  SERVER_HOLD: appliedBy=admin@example.com, appliedTime=2026-01-15T12:00:00.000Z,"
                + " reason=Line1  Line2 Line3 Line4 Line5 Line6 Line7");
    assertThat(appendedSection)
        .contains("  SERVER_UPDATE_PROHIBITED: appliedTime=2026-01-15T12:00:00.000Z");
    assertThat(appendedSection)
        .contains(
            "Active registry lock: registrarId=TheRegistrar, superuser=false,"
                + " lockedAt=2026-01-15T12:00:00.000Z, email=lock@theregistrar.com");
    assertThat(appendedSection).doesNotContain("statuses=");
    assertThat(appendedSection).doesNotContain("subordinateHosts=");
    assertThat(appendedSection).doesNotContain("currentSponsorRegistrarId=");
    assertThat(appendedSection).doesNotContain("\r");
    assertThat(appendedSection).doesNotContain("\u000B");
    assertThat(appendedSection).doesNotContain("\u000C");
    assertThat(appendedSection).doesNotContain("\u0085");
    assertThat(appendedSection).doesNotContain("\u2028");
    assertThat(appendedSection).doesNotContain("\u2029");
  }
}
