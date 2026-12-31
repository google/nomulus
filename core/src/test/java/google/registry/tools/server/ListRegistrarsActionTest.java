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

package google.registry.tools.server;

import static google.registry.testing.CertificateSamples.SAMPLE_CERT;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT2;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT2_HASH;
import static google.registry.testing.CertificateSamples.SAMPLE_CERT_HASH;
import static google.registry.testing.DatabaseHelper.createTlds;
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.persistNewRegistrar;
import static google.registry.testing.DatabaseHelper.persistResource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import google.registry.model.registrar.Registrar.State;
import google.registry.model.registrar.Registrar.Type;
import java.time.Instant;
import java.util.Optional;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link ListRegistrarsAction}. */
class ListRegistrarsActionTest extends ListActionTestCase {

  private ListRegistrarsAction action;

  @BeforeEach
  void beforeEach() {
    action = new ListRegistrarsAction();
    createTlds("xn--q9jyb4c", "example");
    // Ensure that NewRegistrar only has access to xn--q9jyb4c and that TheRegistrar only has access
    // to example.
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedTlds(ImmutableSet.of("xn--q9jyb4c"))
            .build());
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setAllowedTlds(ImmutableSet.of("example"))
            .build());
  }

  @Test
  void testRun_noParameters() {
    testRunSuccess(
        action,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        "^NewRegistrar$",
        "^TheRegistrar$");
  }

  @Test
  void testRun_withParameters() {
    testRunSuccess(
        action,
        Optional.of("allowedTlds"),
        Optional.empty(),
        Optional.empty(),
        "^clientId\\s+allowedTlds\\s*$",
        "-+\\s+-+\\s*$",
        "^NewRegistrar\\s+\\[xn--q9jyb4c\\]\\s*$",
        "^TheRegistrar\\s+\\[example\\]\\s*$");
  }

  @Test
  void testRun_withWildcard() {
    testRunSuccess(
        action,
        Optional.of("*"),
        Optional.empty(),
        Optional.empty(),
        "^clientId\\s+.*allowedTlds",
        "^-+\\s+-+",
        "^NewRegistrar\\s+.*\\[xn--q9jyb4c\\]",
        "^TheRegistrar\\s+.*\\[example\\]");
  }

  @Test
  void testRun_withBadField_returnsError() {
    testRunError(
        action,
        Optional.of("badfield"),
        Optional.empty(),
        Optional.empty(),
        "^Field 'badfield' not found - recognized fields are:");
  }

  @Test
  void testRun_withCertHostnameAndRevokedHashFields() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(
                ImmutableList.of("epp1.example.tld", "epp2.example.tld"))
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    testRunSuccess(
        action,
        Optional.of("allowedEppClientCertificateHostnames,revokedClientCertificateHashes"),
        Optional.empty(),
        Optional.empty(),
        "^clientId\\s+allowedEppClientCertificateHostnames\\s+revokedClientCertificateHashes\\s*$",
        "^-+\\s+-+\\s+-+\\s*$",
        "^NewRegistrar\\s+\\[epp1\\.example\\.tld, epp2\\.example\\.tld\\]\\s+\\["
            + Pattern.quote(SAMPLE_CERT_HASH)
            + "\\]\\s*$",
        "^TheRegistrar\\s+\\[\\]\\s+\\[\\]\\s*$");
  }

  @Test
  void testRun_withWildcard_includesCertHostnameAndRevokedHashFields() {
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("epp.example.tld"))
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    testRunSuccess(
        action,
        Optional.of("*"),
        Optional.empty(),
        Optional.empty(),
        "^clientId\\s+.*allowedEppClientCertificateHostnames.*revokedClientCertificateHashes",
        "^-+\\s+-+",
        "^NewRegistrar\\s+.*\\[epp\\.example\\.tld\\].*\\["
            + Pattern.quote(SAMPLE_CERT_HASH)
            + "\\]",
        "^TheRegistrar\\s+.*\\[\\].*\\[\\]");
  }

  @Test
  void testRun_fingerprintOnly_filtersToPinnedCertWithoutHostnames() {
    Instant now = Instant.parse("2020-11-01T00:00:00Z");
    // NewRegistrar: primary pinned cert, no hostnames -> included.
    persistResource(
        loadRegistrar("NewRegistrar").asBuilder().setClientCertificate(SAMPLE_CERT, now).build());
    // TheRegistrar: failover pinned cert only, no hostnames -> included.
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setFailoverClientCertificate(SAMPLE_CERT2, now)
            .build());
    // PinnedRevoked: primary + failover pinned certs + revoked hash, no hostnames -> included.
    persistResource(
        persistNewRegistrar("PinnedRevoked")
            .asBuilder()
            .setClientCertificate(SAMPLE_CERT, now)
            .setFailoverClientCertificate(SAMPLE_CERT2, now)
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    // DualPrimary: primary pinned cert + hostnames -> excluded.
    persistResource(
        persistNewRegistrar("DualPrimary")
            .asBuilder()
            .setClientCertificate(SAMPLE_CERT, now)
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("dual.example.tld"))
            .build());
    // DualFailover: failover pinned cert + hostnames -> excluded.
    persistResource(
        persistNewRegistrar("DualFailover")
            .asBuilder()
            .setFailoverClientCertificate(SAMPLE_CERT2, now)
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("dualfailover.example.tld"))
            .build());
    // DualBoth: primary + failover pinned certs + hostnames -> excluded.
    persistResource(
        persistNewRegistrar("DualBoth")
            .asBuilder()
            .setClientCertificate(SAMPLE_CERT, now)
            .setFailoverClientCertificate(SAMPLE_CERT2, now)
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("dualboth.example.tld"))
            .build());
    // ProberPinned: non-REAL (MONITORING) + non-ACTIVE (SUSPENDED) pinned registrar -> included.
    persistResource(
        persistNewRegistrar("ProberPinned", "Prober Pinned", Type.MONITORING, null)
            .asBuilder()
            .setState(State.SUSPENDED)
            .setClientCertificate(SAMPLE_CERT, now)
            .build());
    // HostnameOnly: hostnames only, no pinned cert -> excluded.
    persistResource(
        persistNewRegistrar("HostnameOnly")
            .asBuilder()
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("host.example.tld"))
            .build());
    // RevokedOnly: revoked hash only, no pinned cert or hostnames -> excluded.
    persistResource(
        persistNewRegistrar("RevokedOnly")
            .asBuilder()
            .setRevokedClientCertificateHashes(ImmutableList.of(SAMPLE_CERT_HASH))
            .build());
    // Unconfigured: no pinned cert or hostnames -> excluded.
    persistNewRegistrar("Unconfigured");

    action.fingerprintOnly = true;
    testRunSuccess(
        action,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        "^NewRegistrar\\s*$",
        "^PinnedRevoked\\s*$",
        "^ProberPinned\\s*$",
        "^TheRegistrar\\s*$");

    // When fingerprintOnly is false, all registrars are returned.
    action.fingerprintOnly = false;
    testRunSuccess(
        action,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        "^DualBoth\\s*$",
        "^DualFailover\\s*$",
        "^DualPrimary\\s*$",
        "^HostnameOnly\\s*$",
        "^NewRegistrar\\s*$",
        "^PinnedRevoked\\s*$",
        "^ProberPinned\\s*$",
        "^RevokedOnly\\s*$",
        "^TheRegistrar\\s*$",
        "^Unconfigured\\s*$");
  }

  @Test
  void testRun_fingerprintOnly_withFieldsAndFullFieldNames() {
    Instant now = Instant.parse("2020-11-01T00:00:00Z");
    persistResource(
        loadRegistrar("NewRegistrar").asBuilder().setClientCertificate(SAMPLE_CERT, now).build());
    persistResource(
        persistNewRegistrar("PinnedBoth")
            .asBuilder()
            .setClientCertificate(SAMPLE_CERT, now)
            .setFailoverClientCertificate(SAMPLE_CERT2, now)
            .build());
    persistResource(
        loadRegistrar("TheRegistrar")
            .asBuilder()
            .setFailoverClientCertificate(SAMPLE_CERT2, now)
            .build());
    persistResource(
        persistNewRegistrar("Migrated")
            .asBuilder()
            .setClientCertificate(SAMPLE_CERT, now)
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("epp.migrated.example"))
            .build());

    action.fingerprintOnly = true;
    testRunSuccess(
        action,
        Optional.of(
            "clientCertificateHash,failoverClientCertificateHash,"
                + "allowedEppClientCertificateHostnames"),
        Optional.empty(),
        Optional.of(true),
        "^registrarId\\s+clientCertificateHash\\s+failoverClientCertificateHash\\s+"
            + "allowedEppClientCertificateHostnames\\s*$",
        "^-+\\s+-+\\s+-+\\s+-+\\s*$",
        "^NewRegistrar\\s+" + Pattern.quote(SAMPLE_CERT_HASH) + "\\s+\\[\\]\\s*$",
        "^PinnedBoth\\s+"
            + Pattern.quote(SAMPLE_CERT_HASH)
            + "\\s+"
            + Pattern.quote(SAMPLE_CERT2_HASH)
            + "\\s+\\[\\]\\s*$",
        "^TheRegistrar\\s+" + Pattern.quote(SAMPLE_CERT2_HASH) + "\\s+\\[\\]\\s*$");
  }

  @Test
  void testRun_fingerprintOnly_noneMatching_returnsEmpty() {
    Instant now = Instant.parse("2020-11-01T00:00:00Z");
    persistResource(
        loadRegistrar("NewRegistrar")
            .asBuilder()
            .setClientCertificate(SAMPLE_CERT, now)
            .setAllowedEppClientCertificateHostnames(ImmutableList.of("epp.example.tld"))
            .build());
    action.fingerprintOnly = true;
    testRunSuccess(action, Optional.empty(), Optional.empty(), Optional.empty());
    testRunSuccess(
        action,
        Optional.of("clientCertificateHash,allowedEppClientCertificateHostnames"),
        Optional.empty(),
        Optional.empty());
  }
}
