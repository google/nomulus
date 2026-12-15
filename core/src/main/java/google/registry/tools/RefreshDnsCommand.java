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

package google.registry.tools;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableSortedSet.toImmutableSortedSet;
import static google.registry.dns.DnsUtils.requestDomainDnsRefresh;
import static google.registry.dns.DnsUtils.requestHostDnsRefresh;
import static google.registry.model.tld.Tlds.findTldForNameOrThrow;
import static google.registry.model.tld.Tlds.getTlds;
import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.util.CollectionUtils.nullToEmpty;
import static google.registry.util.DomainNameUtils.canonicalizeAndValidateHostname;
import static java.util.Comparator.naturalOrder;
import static java.util.function.Predicate.not;

import com.beust.jcommander.Parameter;
import com.beust.jcommander.Parameters;
import com.google.common.base.Joiner;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.net.InternetDomainName;
import google.registry.dns.DnsUtils.TargetType;
import google.registry.model.common.DnsRefreshRequest;
import java.util.List;
import javax.annotation.Nullable;

/**
 * Command to enqueue {@link DnsRefreshRequest} rows for one or more domains and/or subordinate
 * hosts under managed TLDs.
 *
 * <p>Names are canonicalized (lowercased, converted to punycode, trailing dot stripped),
 * deduplicated, and validated against managed TLDs and expected label depth, but are intentionally
 * not required to currently exist in the database. This allows operators to enqueue refreshes for
 * already-deleted or purged domains and hosts so DNS writers can remove stale records.
 */
@Parameters(
    separators = " =",
    commandDescription = "Enqueue DNS refresh requests for domains and/or hosts.")
final class RefreshDnsCommand extends ConfirmingCommand {

  @Nullable
  @Parameter(
      names = "--domains",
      description = "Comma-delimited list of fully qualified domain names to refresh.")
  private List<String> domains;

  @Nullable
  @Parameter(
      names = "--hosts",
      description = "Comma-delimited list of fully qualified subordinate host names to refresh.")
  private List<String> hosts;

  private ImmutableSortedSet<String> canonicalDomains = ImmutableSortedSet.of();
  private ImmutableSortedSet<String> canonicalHosts = ImmutableSortedSet.of();

  @Override
  protected void init() {
    canonicalDomains = canonicalizeAndValidate(domains, TargetType.DOMAIN);
    canonicalHosts = canonicalizeAndValidate(hosts, TargetType.HOST);
    checkArgument(
        !canonicalDomains.isEmpty() || !canonicalHosts.isEmpty(),
        "Must specify at least one domain (--domains) or host (--hosts)");
  }

  @Override
  protected String prompt() {
    StringBuilder message =
        new StringBuilder(
            String.format(
                "Enqueue DNS refresh requests for %d domain(s) and %d host(s)?",
                canonicalDomains.size(), canonicalHosts.size()));
    if (!canonicalDomains.isEmpty()) {
      message.append("\nDomains: ").append(Joiner.on(", ").join(canonicalDomains));
    }
    if (!canonicalHosts.isEmpty()) {
      message.append("\nHosts: ").append(Joiner.on(", ").join(canonicalHosts));
    }
    return message.toString();
  }

  @Override
  protected String execute() {
    tm().transact(
            () -> {
              if (!canonicalDomains.isEmpty()) {
                requestDomainDnsRefresh(canonicalDomains);
              }
              if (!canonicalHosts.isEmpty()) {
                requestHostDnsRefresh(canonicalHosts);
              }
            });
    return String.format(
        "Enqueued DNS refresh requests for %d domain(s) and %d host(s).",
        canonicalDomains.size(), canonicalHosts.size());
  }

  private static ImmutableSortedSet<String> canonicalizeAndValidate(
      @Nullable List<String> rawNames, TargetType type) {
    return nullToEmpty(rawNames).stream()
        .map(String::trim)
        .filter(not(String::isEmpty))
        .map(name -> canonicalizeAndValidateName(name, type))
        .collect(toImmutableSortedSet(naturalOrder()));
  }

  private static String canonicalizeAndValidateName(String rawName, TargetType type) {
    String canonical = canonicalizeAndValidateHostname(rawName);
    checkArgument(
        !getTlds().contains(canonical), "Cannot refresh DNS for a TLD itself: %s", canonical);
    InternetDomainName parsed = InternetDomainName.from(canonical);
    InternetDomainName tld = findTldForNameOrThrow(parsed);
    switch (type) {
      case DOMAIN ->
          // Guard against passing a subordinate host to --domains, which DNS writers would treat as
          // an absent domain and use to delete existing glue records at that hostname.
          checkArgument(
              parsed.parts().size() == tld.parts().size() + 1,
              "Domain name %s must be directly under TLD %s (use --hosts for subordinate hosts)",
              canonical,
              tld);
      case HOST ->
          checkArgument(
              parsed.parts().size() >= tld.parts().size() + 2,
              "Host name %s must be at least two labels under TLD %s (use --domains for domains)",
              canonical,
              tld);
    }
    return canonical;
  }
}
