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

package google.registry.flows;

import static com.google.monitoring.metrics.contrib.LongMetricSubject.assertThat;

import google.registry.model.eppoutput.Result.Code;
import google.registry.monitoring.whitebox.EppMetric;
import google.registry.monitoring.whitebox.EppMetric.CertificateAuthMechanism;
import google.registry.testing.FakeClock;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link EppMetrics}. */
class EppMetricsTest {

  private static final Instant NOW = Instant.parse("2020-11-01T00:00:00Z");

  private final FakeClock clock = new FakeClock(NOW);
  private final EppMetrics eppMetrics = new EppMetrics();

  @BeforeEach
  void beforeEach() {
    EppMetrics.eppLoginAuth.reset();
  }

  @AfterEach
  void afterEach() {
    EppMetrics.eppLoginAuth.reset();
  }

  @Test
  void testIncrementEppRequests_incrementsLoginAuthForHostnameAndFingerprintOnSuccess() {
    eppMetrics.incrementEppRequests(
        EppMetric.builderForRequest(clock)
            .setCommandNameFromFlow("LoginFlow")
            .setRegistrarId("NewRegistrar")
            .setStatus(Code.SUCCESS)
            .setCertAuthMechanism(Optional.of(CertificateAuthMechanism.HOSTNAME))
            .build());
    eppMetrics.incrementEppRequests(
        EppMetric.builderForRequest(clock)
            .setCommandNameFromFlow("LoginFlow")
            .setRegistrarId("TheRegistrar")
            .setStatus(Code.SUCCESS)
            .setCertAuthMechanism(Optional.of(CertificateAuthMechanism.FINGERPRINT))
            .build());

    assertThat(EppMetrics.eppLoginAuth)
        .hasValueForLabels(1, "NewRegistrar", "hostname")
        .and()
        .hasValueForLabels(1, "TheRegistrar", "fingerprint")
        .and()
        .hasNoOtherValues();
  }

  @Test
  void testIncrementEppRequests_skipsLoginAuthWhenMechanismAbsentOrStatusNotSuccess() {
    eppMetrics.incrementEppRequests(
        EppMetric.builderForRequest(clock)
            .setCommandNameFromFlow("DomainCheckFlow")
            .setRegistrarId("NewRegistrar")
            .setStatus(Code.SUCCESS)
            .build());
    eppMetrics.incrementEppRequests(
        EppMetric.builderForRequest(clock)
            .setCommandNameFromFlow("LoginFlow")
            .setRegistrarId("NewRegistrar")
            .setStatus(Code.AUTHENTICATION_ERROR_CLOSING_CONNECTION)
            .setCertAuthMechanism(Optional.of(CertificateAuthMechanism.HOSTNAME))
            .build());
    eppMetrics.incrementEppRequests(
        EppMetric.builderForRequest(clock)
            .setCommandNameFromFlow("LoginFlow")
            .setRegistrarId("NewRegistrar")
            .setCertAuthMechanism(Optional.of(CertificateAuthMechanism.FINGERPRINT))
            .build());

    assertThat(EppMetrics.eppLoginAuth).hasNoOtherValues();
  }
}
