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

package google.registry.rde;

import static com.google.common.truth.Truth.assertThat;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.persistResource;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.api.services.dataflow.model.Job;
import com.google.api.services.dataflow.model.LaunchFlexTemplateRequest;
import com.google.api.services.dataflow.model.LaunchFlexTemplateResponse;
import com.google.cloud.storage.contrib.nio.testing.LocalStorageHelper;
import com.google.common.collect.ImmutableSet;
import google.registry.beam.BeamActionTestBase;
import google.registry.gcs.GcsUtils;
import google.registry.model.tld.Tld;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.request.HttpException.BadRequestException;
import google.registry.testing.FakeClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Unit tests for {@link RdeStagingAction}. */
public class RdeStagingActionTest extends BeamActionTestBase {

  private final FakeClock clock = new FakeClock();
  private final GcsUtils gcsUtils = new GcsUtils(LocalStorageHelper.getOptions());
  private final RdeStagingAction action = new RdeStagingAction();

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().withClock(clock).buildIntegrationTestExtension();

  @BeforeEach
  @Override
  public void beforeEach() throws Exception {
    super.beforeEach();
    action.clock = clock;
    action.lenient = false;
    action.projectId = "projectId";
    action.jobRegion = "jobRegion";
    action.rdeBucket = "rde-bucket";
    action.pendingDepositChecker = new PendingDepositChecker();
    action.pendingDepositChecker.brdaDayOfWeek = DayOfWeek.TUESDAY.getValue();
    action.pendingDepositChecker.brdaInterval = Duration.ofDays(7);
    action.pendingDepositChecker.clock = clock;
    action.pendingDepositChecker.rdeInterval = Duration.ofDays(1);
    action.gcsUtils = gcsUtils;
    action.response = response;
    action.transactionCooldown = Duration.ZERO;
    action.stagingKeyBytes = "ABCE".getBytes(StandardCharsets.UTF_8);
    action.directory = Optional.empty();
    action.modeStrings = ImmutableSet.of();
    action.tlds = ImmutableSet.of();
    action.watermarks = ImmutableSet.of();
    action.revision = Optional.empty();
    action.dataflow = dataflow;
    action.machineType = "machine-type";
  }

  @Test
  void testRun_modeInNonManualMode_throwsException() {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.modeStrings = ImmutableSet.of("full");
    assertThrows(BadRequestException.class, action::run);
    verifyNoMoreInteractions(dataflow);
  }

  @Test
  void testRun_tldInNonManualMode_throwsException() {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.tlds = ImmutableSet.of("tld");
    assertThrows(BadRequestException.class, action::run);
    verifyNoMoreInteractions(dataflow);
  }

  @Test
  void testRun_watermarkInNonManualMode_throwsException() {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.watermarks = ImmutableSet.of(clock.now());
    assertThrows(BadRequestException.class, action::run);
    verifyNoMoreInteractions(dataflow);
  }

  @Test
  void testRun_revisionInNonManualMode_throwsException() {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.revision = Optional.of(42);
    assertThrows(BadRequestException.class, action::run);
    verifyNoMoreInteractions(dataflow);
  }

  @Test
  void testRun_noTlds_returns204() {
    action.run();
    assertThat(response.getStatus()).isEqualTo(204);
    verifyNoMoreInteractions(dataflow);
  }

  @Test
  void testRun_tldWithoutEscrowEnabled_returns204() {
    createTld("lol");
    persistResource(Tld.get("lol").asBuilder().setEscrowEnabled(false).build());
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.run();
    assertThat(response.getStatus()).isEqualTo(204);
    verifyNoMoreInteractions(dataflow);
  }

  @Test
  void testRun_tldWithEscrowEnabled_launchesPipeline() throws Exception {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.run();
    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getPayload()).contains("Launched RDE pipeline: jobid");
    verify(templates, times(1))
        .launch(eq("projectId"), eq("jobRegion"), any(LaunchFlexTemplateRequest.class));
  }

  @Test
  void testRun_pipelineLaunchFails_returns500() throws Exception {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    when(launch.execute()).thenThrow(new IOException("dataflow unavailable"));
    action.run();
    assertThat(response.getStatus()).isEqualTo(500);
    assertThat(response.getPayload()).isEqualTo("Pipeline launch failed: dataflow unavailable");
  }

  @Test
  void testRun_withinTransactionCooldown_getsExcludedAndReturns204() {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:04:59Z"));
    action.transactionCooldown = Duration.ofMinutes(5);
    action.run();
    assertThat(response.getStatus()).isEqualTo(204);
    verifyNoMoreInteractions(dataflow);
  }

  @Test
  void testRun_afterTransactionCooldown_runsPipeline() throws Exception {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:05:00Z"));
    action.transactionCooldown = Duration.ofMinutes(5);
    action.run();
    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getPayload()).contains("Launched RDE pipeline: jobid");
    verify(templates, times(1))
        .launch(eq("projectId"), eq("jobRegion"), any(LaunchFlexTemplateRequest.class));
  }

  @Test
  void testManualRun_emptyMode_throwsException() {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.manual = true;
    action.directory = Optional.of("test/");
    action.modeStrings = ImmutableSet.of();
    action.tlds = ImmutableSet.of("lol");
    action.watermarks = ImmutableSet.of(clock.now());
    assertThrows(BadRequestException.class, action::run);
  }

  @Test
  void testManualRun_invalidMode_throwsException() {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.manual = true;
    action.directory = Optional.of("test/");
    action.modeStrings = ImmutableSet.of("full", "thing");
    action.tlds = ImmutableSet.of("lol");
    action.watermarks = ImmutableSet.of(clock.now());
    assertThrows(BadRequestException.class, action::run);
  }

  @Test
  void testManualRun_emptyTld_throwsException() {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.manual = true;
    action.directory = Optional.of("test/");
    action.modeStrings = ImmutableSet.of("full");
    action.tlds = ImmutableSet.of();
    action.watermarks = ImmutableSet.of(clock.now());
    assertThrows(BadRequestException.class, action::run);
  }

  @Test
  void testManualRun_emptyWatermark_throwsException() {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.manual = true;
    action.directory = Optional.of("test/");
    action.modeStrings = ImmutableSet.of("full");
    action.tlds = ImmutableSet.of("lol");
    action.watermarks = ImmutableSet.of();
    assertThrows(BadRequestException.class, action::run);
  }

  @Test
  void testManualRun_nonDayStartWatermark_throwsException() {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.manual = true;
    action.directory = Optional.of("test/");
    action.modeStrings = ImmutableSet.of("full");
    action.tlds = ImmutableSet.of("lol");
    action.watermarks = ImmutableSet.of(Instant.parse("2001-01-01T01:36:45Z"));
    assertThrows(BadRequestException.class, action::run);
  }

  @Test
  void testManualRun_invalidRevision_throwsException() {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.manual = true;
    action.directory = Optional.of("test/");
    action.modeStrings = ImmutableSet.of("full");
    action.tlds = ImmutableSet.of("lol");
    action.watermarks = ImmutableSet.of(Instant.parse("2001-01-01T00:00:00Z"));
    action.revision = Optional.of(-1);
    assertThrows(BadRequestException.class, action::run);
  }

  @Test
  void testManualRun_validParameters_runsPipeline() throws Exception {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.manual = true;
    action.directory = Optional.of("test/");
    action.modeStrings = ImmutableSet.of("full");
    action.tlds = ImmutableSet.of("lol");
    action.watermarks =
        ImmutableSet.of(
            Instant.parse("1999-12-31T00:00:00Z"), Instant.parse("2001-01-01T00:00:00Z"));
    action.run();
    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getPayload()).contains("Launched RDE pipeline: jobid, jobid1");
    verify(templates, times(2))
        .launch(eq("projectId"), eq("jobRegion"), any(LaunchFlexTemplateRequest.class));
  }

  @Test
  void testManualRun_partialPipelineLaunchFailure_returns500() throws Exception {
    createTldWithEscrowEnabled("lol");
    clock.setTo(Instant.parse("2000-01-01T00:00:00Z"));
    action.manual = true;
    action.directory = Optional.of("test/");
    action.modeStrings = ImmutableSet.of("full");
    action.tlds = ImmutableSet.of("lol");
    action.watermarks =
        ImmutableSet.of(
            Instant.parse("1999-12-31T00:00:00Z"),
            Instant.parse("2000-01-01T00:00:00Z"),
            Instant.parse("2001-01-01T00:00:00Z"));
    when(launch.execute())
        .thenThrow(new IOException("quota exceeded"))
        .thenReturn(new LaunchFlexTemplateResponse().setJob(new Job().setId("jobid-second")))
        .thenThrow(new IOException("backend error"));
    action.run();
    assertThat(response.getStatus()).isEqualTo(500);
    assertThat(response.getPayload())
        .isEqualTo(
            "Pipeline launch failed: quota exceeded; Pipeline launch failed: backend error"
                + " (launched: jobid-second)");
    verify(templates, times(3))
        .launch(eq("projectId"), eq("jobRegion"), any(LaunchFlexTemplateRequest.class));
  }

  private static void createTldWithEscrowEnabled(final String tld) {
    createTld(tld);
    persistResource(Tld.get(tld).asBuilder().setEscrowEnabled(true).build());
  }
}
