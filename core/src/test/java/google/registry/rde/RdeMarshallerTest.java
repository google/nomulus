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
import static google.registry.testing.DatabaseHelper.loadRegistrar;
import static google.registry.testing.DatabaseHelper.newDomain;
import static google.registry.xml.ValidationMode.STRICT;

import google.registry.model.domain.Domain;
import google.registry.model.rde.RdeMode;
import google.registry.persistence.transaction.JpaTestExtensions;
import google.registry.persistence.transaction.JpaTestExtensions.JpaIntegrationTestExtension;
import google.registry.xml.XmlTestUtils;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Unit tests for {@link RdeMarshaller}. */
public class RdeMarshallerTest {

  private static final String DECLARATION =
      "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n";

  @RegisterExtension
  final JpaIntegrationTestExtension jpa =
      new JpaTestExtensions.Builder().buildIntegrationTestExtension();

  @Test
  void testMarshalRegistrar_validData_producesXmlFragment() throws Exception {
    DepositFragment fragment =
        new RdeMarshaller(STRICT).marshalRegistrar(loadRegistrar("TheRegistrar"));
    assertThat(fragment.type()).isEqualTo(RdeResourceType.REGISTRAR);
    assertThat(fragment.error()).isEmpty();
    String expected =
        """
        <rdeRegistrar:registrar>
            <rdeRegistrar:id>TheRegistrar</rdeRegistrar:id>
            <rdeRegistrar:name>The Registrar</rdeRegistrar:name>
            <rdeRegistrar:gurid>1</rdeRegistrar:gurid>
            <rdeRegistrar:status>ok</rdeRegistrar:status>
            <rdeRegistrar:postalInfo type="loc">
                <rdeRegistrar:addr>
                    <rdeRegistrar:street>123 Example Bőulevard</rdeRegistrar:street>
                    <rdeRegistrar:city>Williamsburg</rdeRegistrar:city>
                    <rdeRegistrar:sp>NY</rdeRegistrar:sp>
                    <rdeRegistrar:pc>11211</rdeRegistrar:pc>
                    <rdeRegistrar:cc>US</rdeRegistrar:cc>
                </rdeRegistrar:addr>
            </rdeRegistrar:postalInfo>
            <rdeRegistrar:postalInfo type="int">
                <rdeRegistrar:addr>
                    <rdeRegistrar:street>123 Example Boulevard</rdeRegistrar:street>
                    <rdeRegistrar:city>Williamsburg</rdeRegistrar:city>
                    <rdeRegistrar:sp>NY</rdeRegistrar:sp>
                    <rdeRegistrar:pc>11211</rdeRegistrar:pc>
                    <rdeRegistrar:cc>US</rdeRegistrar:cc>
                </rdeRegistrar:addr>
            </rdeRegistrar:postalInfo>
            <rdeRegistrar:voice>+1.2223334444</rdeRegistrar:voice>
            <rdeRegistrar:email>the.registrar@example.com</rdeRegistrar:email>
            <rdeRegistrar:url>http://my.fake.url</rdeRegistrar:url>
            <rdeRegistrar:whoisInfo>
                <rdeRegistrar:name>whois.nic.fakewhois.example</rdeRegistrar:name>
            </rdeRegistrar:whoisInfo>
            <rdeRegistrar:crDate>mine eyes have seen the glory</rdeRegistrar:crDate>
            <rdeRegistrar:upDate>of the coming of the borg</rdeRegistrar:upDate>
        </rdeRegistrar:registrar>
        """;
    XmlTestUtils.assertXmlEquals(DECLARATION + expected, DECLARATION + fragment.xml(),
        "registrar.crDate",
        "registrar.upDate");
  }

  @Test
  void testMarshalRegistrar_unicodeCharacters_dontGetMangled() {
    DepositFragment fragment =
        new RdeMarshaller(STRICT).marshalRegistrar(loadRegistrar("TheRegistrar"));
    assertThat(fragment.xml()).contains("123 Example Bőulevard");
  }

  @Test
  void testMarshalDomain_largeYear_validatesAgainstXsd() throws Exception {
    createTld("tld");
    Domain initialDomain = newDomain("example.tld");
    Domain domain =
        initialDomain
            .asBuilder()
            .setRegistrationExpirationTime(Instant.parse("+294247-01-10T04:00:54Z"))
            .build();

    DepositFragment fragment = new RdeMarshaller(STRICT).marshalDomain(domain, RdeMode.FULL);
    assertThat(fragment.error()).isEmpty();
    assertThat(fragment.xml())
        .contains("<rdeDomain:exDate>294247-01-10T04:00:54.000Z</rdeDomain:exDate>");
  }

  @Test
  void testMarshalRdeEppParams_includesAllocationToken() {
    String xml = new RdeMarshaller(STRICT).marshalRdeEppParams();
    assertThat(xml).contains("<epp:extURI>urn:ietf:params:xml:ns:allocationToken-1.0</epp:extURI>");
  }
}
