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

import static google.registry.persistence.transaction.TransactionManagerFactory.tm;
import static google.registry.util.DateTimeUtils.formatInstant;
import static java.util.Comparator.comparing;
import static java.util.Comparator.naturalOrder;

import com.beust.jcommander.Parameters;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import google.registry.model.common.TimedTransitionProperty;
import google.registry.model.domain.token.AllocationToken;
import google.registry.model.domain.token.AllocationToken.TokenStatus;
import google.registry.model.tld.Tld;
import google.registry.persistence.VKey;
import java.time.Instant;

/**
 * Read-only command printing one comma-separated line per ended or cancelled default promo token
 * across all {@code REAL} and {@code TEST} TLDs ({@code token,endedTime,[tld1, tld2]}, UTC ISO-8601
 * with {@code .000Z} precision, or {@code MISSING} in place of {@code endedTime} if the token does
 * not exist), with no header. Tokens and TLD lists are deduplicated and sorted. Prints {@code No
 * expired default promo tokens found.} when no lines are emitted.
 */
@Parameters(
    separators = " =",
    commandDescription = "Lists ended or cancelled default promo tokens across all TLDs.")
final class ListEndedDefaultPromoTokensCommand implements Command {

  @Override
  public void run() {
    ImmutableList<String> lines = tm().transact(ListEndedDefaultPromoTokensCommand::collectLines);
    if (lines.isEmpty()) {
      System.out.println("No expired default promo tokens found.");
    } else {
      lines.forEach(System.out::println);
    }
  }

  // Direct tm() reads bypass static caches for a fresh single-transaction snapshot.
  private static ImmutableList<String> collectLines() {
    ImmutableSetMultimap.Builder<VKey<AllocationToken>, String> tldsByKeyBuilder =
        ImmutableSetMultimap.<VKey<AllocationToken>, String>builder()
            .orderKeysBy(comparing(k -> k.getKey().toString()))
            .orderValuesBy(naturalOrder());
    for (Tld tld : tm().loadAllOf(Tld.class)) {
      for (VKey<AllocationToken> key : tld.getDefaultPromoTokens()) {
        tldsByKeyBuilder.put(key, tld.getTldStr());
      }
    }
    ImmutableSetMultimap<VKey<AllocationToken>, String> tldsByKey = tldsByKeyBuilder.build();
    if (tldsByKey.isEmpty()) {
      return ImmutableList.of();
    }
    ImmutableMap<VKey<? extends AllocationToken>, AllocationToken> tokens =
        tm().loadByKeysIfPresent(tldsByKey.keySet());
    ImmutableList.Builder<String> lines = ImmutableList.builder();
    for (VKey<AllocationToken> key : tldsByKey.keySet()) {
      String tokenStr = key.getKey().toString();
      ImmutableSet<String> tlds = tldsByKey.get(key);
      AllocationToken token = tokens.get(key);
      if (token == null) {
        lines.add(String.format("%s,MISSING,%s", tokenStr, tlds));
        continue;
      }
      TimedTransitionProperty<TokenStatus> transitions = token.getTokenStatusTransitions();
      if (!isTerminal(transitions.getValueAtTime(tm().getTxTime()))) {
        continue;
      }
      Instant endedAt = transitions.toValueMap().lastKey();
      lines.add(String.format("%s,%s,%s", tokenStr, formatInstant(endedAt), tlds));
    }
    return lines.build();
  }

  private static boolean isTerminal(TokenStatus status) {
    return switch (status) {
      case ENDED, CANCELLED -> true;
      case NOT_STARTED, VALID -> false;
    };
  }
}
