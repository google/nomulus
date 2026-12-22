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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static google.registry.model.domain.token.AllocationToken.TokenStatus.CANCELLED;
import static google.registry.model.domain.token.AllocationToken.TokenStatus.ENDED;
import static google.registry.model.domain.token.AllocationToken.TokenStatus.NOT_STARTED;
import static google.registry.model.domain.token.AllocationToken.TokenStatus.VALID;
import static google.registry.model.domain.token.AllocationToken.TokenType.DEFAULT_PROMO;
import static google.registry.model.tld.Tld.TldState.GENERAL_AVAILABILITY;
import static google.registry.model.tld.Tld.TldType.TEST;
import static google.registry.testing.DatabaseHelper.createTld;
import static google.registry.testing.DatabaseHelper.deleteResource;
import static google.registry.testing.DatabaseHelper.newTld;
import static google.registry.testing.DatabaseHelper.persistResource;
import static google.registry.util.DateTimeUtils.START_INSTANT;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.beust.jcommander.ParameterException;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import google.registry.model.domain.token.AllocationToken;
import google.registry.model.domain.token.AllocationToken.TokenStatus;
import google.registry.model.tld.Tld;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Tests for {@link ListEndedDefaultPromoTokensCommand}. */
final class ListEndedDefaultPromoTokensCommandTest
    extends CommandTestCase<ListEndedDefaultPromoTokensCommand> {

  private static final Instant NOW = Instant.parse("2024-03-27T10:15:30.000Z");
  private static final Instant TWO_HOURS_BEFORE = Instant.parse("2024-03-27T08:15:30.000Z");
  private static final Instant ONE_HOUR_BEFORE = Instant.parse("2024-03-27T09:15:30.000Z");
  private static final Instant THIRTY_MIN_BEFORE = Instant.parse("2024-03-27T09:45:30.000Z");
  private static final Instant THIRTY_MIN_BEFORE_MILLIS = Instant.parse("2024-03-27T09:45:30.105Z");
  private static final Instant ONE_HOUR_AFTER = Instant.parse("2024-03-27T11:15:30.000Z");
  private static final Instant FRACTIONAL_END = Instant.parse("2024-03-27T10:15:30.105Z");

  private static final ImmutableSortedMap<Instant, TokenStatus> ENDED_TRANSITIONS =
      ImmutableSortedMap.of(
          START_INSTANT, NOT_STARTED, TWO_HOURS_BEFORE, VALID, ONE_HOUR_BEFORE, ENDED);

  @BeforeEach
  void beforeEach() {
    fakeClock.setTo(NOW);
  }

  @Test
  void testEmptyDatabase_printsNoExpiredTokensMessage() throws Exception {
    runCommand();
    assertStdoutIs("No expired default promo tokens found.\n");
    assertThat(getStderrAsString()).isEmpty();
  }

  @Test
  void testEmptyDefaultPromoTokens_printsNoExpiredTokensMessage() throws Exception {
    createTld("alpha");
    attachDefaultPromoTokens(createTld("beta"));

    runCommand();
    assertStdoutIs("No expired default promo tokens found.\n");
    assertThat(getStderrAsString()).isEmpty();
  }

  @Test
  void testNonTerminalTokens_printsNoExpiredTokensMessage() throws Exception {
    Tld tld = createTld("alpha");
    attachDefaultPromoTokens(
        tld,
        persistToken("not-started", ImmutableSortedMap.of(START_INSTANT, NOT_STARTED)),
        persistToken(
            "future-valid",
            ImmutableSortedMap.of(START_INSTANT, NOT_STARTED, ONE_HOUR_AFTER, VALID)),
        persistToken(
            "valid", ImmutableSortedMap.of(START_INSTANT, NOT_STARTED, ONE_HOUR_BEFORE, VALID)),
        persistToken(
            "future-cancelled",
            ImmutableSortedMap.of(START_INSTANT, NOT_STARTED, ONE_HOUR_AFTER, CANCELLED)),
        persistToken(
            "future-ended",
            ImmutableSortedMap.of(
                START_INSTANT, NOT_STARTED, ONE_HOUR_BEFORE, VALID, ONE_HOUR_AFTER, ENDED)));

    runCommand();
    assertStdoutIs("No expired default promo tokens found.\n");
    assertThat(getStderrAsString()).isEmpty();
  }

  @Test
  void testEndedAndCancelledTokens_realAndTestTldsSortedAndReadOnly() throws Exception {
    Tld realTld = createTld("alpha");
    Tld testTld =
        persistResource(
            newTld(
                "testtld",
                "TESTTLD",
                ImmutableSortedMap.of(START_INSTANT, GENERAL_AVAILABILITY),
                TEST));
    AllocationToken promo10 = persistToken("promo-10", ENDED_TRANSITIONS);
    AllocationToken promo2 =
        persistToken(
            "promo-2",
            ImmutableSortedMap.of(START_INSTANT, NOT_STARTED, THIRTY_MIN_BEFORE_MILLIS, CANCELLED));
    AllocationToken promoCancelled =
        persistToken(
            "promo-cancelled",
            ImmutableSortedMap.of(
                START_INSTANT, NOT_STARTED, TWO_HOURS_BEFORE, VALID, THIRTY_MIN_BEFORE, CANCELLED));
    AllocationToken promoValid =
        persistToken(
            "promo-valid",
            ImmutableSortedMap.of(START_INSTANT, NOT_STARTED, ONE_HOUR_BEFORE, VALID));
    AllocationToken testEnded =
        persistToken("test-ended", ImmutableSet.of("testtld"), ENDED_TRANSITIONS);
    Tld savedReal = attachDefaultPromoTokens(realTld, promo2, promoCancelled, promoValid, promo10);
    Tld savedTest = attachDefaultPromoTokens(testTld, testEnded);

    runCommand();
    assertStdoutIs(
        """
        promo-10,2024-03-27T09:15:30.000Z,[alpha]
        promo-2,2024-03-27T09:45:30.105Z,[alpha]
        promo-cancelled,2024-03-27T09:45:30.000Z,[alpha]
        test-ended,2024-03-27T09:15:30.000Z,[testtld]
        """);
    assertThat(getStderrAsString()).isEmpty();
    assertThat(reloadResource(savedReal)).isEqualTo(savedReal);
    assertThat(reloadResource(savedTest)).isEqualTo(savedTest);
    assertThat(reloadResource(promo10)).isEqualTo(promo10);
    assertThat(reloadResource(promo2)).isEqualTo(promo2);
    assertThat(reloadResource(promoCancelled)).isEqualTo(promoCancelled);
    assertThat(reloadResource(promoValid)).isEqualTo(promoValid);
    assertThat(reloadResource(testEnded)).isEqualTo(testEnded);
  }

  @Test
  void testTemporalBoundaries_exactNowIncludedAndFutureExcluded() throws Exception {
    Tld tld = createTld("alpha");
    attachDefaultPromoTokens(
        tld,
        persistToken(
            "ended-now",
            ImmutableSortedMap.of(
                START_INSTANT, NOT_STARTED, ONE_HOUR_BEFORE, VALID, FRACTIONAL_END, ENDED)),
        persistToken(
            "cancelled-now",
            ImmutableSortedMap.of(
                START_INSTANT, NOT_STARTED, ONE_HOUR_BEFORE, VALID, FRACTIONAL_END, CANCELLED)),
        persistToken(
            "ended-1ms-later",
            ImmutableSortedMap.of(
                START_INSTANT,
                NOT_STARTED,
                ONE_HOUR_BEFORE,
                VALID,
                FRACTIONAL_END.plusMillis(1),
                ENDED)));

    fakeClock.setTo(FRACTIONAL_END);
    runCommand();
    assertStdoutIs(
        """
        cancelled-now,2024-03-27T10:15:30.105Z,[alpha]
        ended-now,2024-03-27T10:15:30.105Z,[alpha]
        """);
    assertThat(getStderrAsString()).isEmpty();
  }

  @Test
  void testTemporalBoundaries_oneNanoBeforeExcluded() throws Exception {
    Tld tld = createTld("alpha");
    attachDefaultPromoTokens(
        tld,
        persistToken(
            "cancelled-1ns-later",
            ImmutableSortedMap.of(
                START_INSTANT, NOT_STARTED, ONE_HOUR_BEFORE, VALID, FRACTIONAL_END, CANCELLED)));

    fakeClock.setTo(FRACTIONAL_END.minusNanos(1));
    runCommand();
    assertStdoutIs("No expired default promo tokens found.\n");
    assertThat(getStderrAsString()).isEmpty();
  }

  @Test
  void testMultiTldSharingAndIntraTldDeduplication() throws Exception {
    Tld xa = createTld("xa");
    Tld punycode = createTld("xn--q9jyb4c");
    Tld alpha = createTld("alpha");
    Tld hyphenated = createTld("x-a");
    AllocationToken sharedEnded =
        persistToken(
            "shared-ended",
            ImmutableSet.of("alpha", "x-a", "xa", "xn--q9jyb4c"),
            ENDED_TRANSITIONS);
    attachDefaultPromoTokens(xa, sharedEnded, sharedEnded);
    attachDefaultPromoTokens(punycode, sharedEnded);
    attachDefaultPromoTokens(alpha, sharedEnded, sharedEnded);
    attachDefaultPromoTokens(hyphenated, sharedEnded);

    runCommand();
    assertStdoutIs("shared-ended,2024-03-27T09:15:30.000Z,[alpha, x-a, xa, xn--q9jyb4c]\n");
    assertThat(getStderrAsString()).isEmpty();
  }

  @Test
  void testMissingTokens_onlyMissing() throws Exception {
    Tld beta = createTld("beta");
    Tld alpha = createTld("alpha");
    AllocationToken onlyAlpha = persistToken("only-alpha", ENDED_TRANSITIONS);
    AllocationToken sharedMissing =
        persistToken("shared-missing", ImmutableSet.of("alpha", "beta"), ENDED_TRANSITIONS);
    attachDefaultPromoTokens(alpha, onlyAlpha, sharedMissing, sharedMissing);
    attachDefaultPromoTokens(beta, sharedMissing);
    deleteResource(onlyAlpha);
    deleteResource(sharedMissing);

    runCommand();
    assertStdoutIs(
        """
        only-alpha,MISSING,[alpha]
        shared-missing,MISSING,[alpha, beta]
        """);
    assertThat(getStderrAsString()).isEmpty();
  }

  @Test
  void testMissingTokens_mixedWithEnded() throws Exception {
    Tld beta = createTld("beta");
    Tld alpha = createTld("alpha");
    AllocationToken aEnded = persistToken("a-ended", ENDED_TRANSITIONS);
    AllocationToken zEnded = persistToken("z-ended", ImmutableSet.of("beta"), ENDED_TRANSITIONS);
    AllocationToken sharedMissing =
        persistToken("shared-missing", ImmutableSet.of("alpha", "beta"), ENDED_TRANSITIONS);
    attachDefaultPromoTokens(alpha, sharedMissing, aEnded, sharedMissing);
    attachDefaultPromoTokens(beta, zEnded, sharedMissing);
    deleteResource(sharedMissing);

    runCommand();
    assertStdoutIs(
        """
        a-ended,2024-03-27T09:15:30.000Z,[alpha]
        shared-missing,MISSING,[alpha, beta]
        z-ended,2024-03-27T09:15:30.000Z,[beta]
        """);
    assertThat(getStderrAsString()).isEmpty();
  }

  @Test
  void testPercentSignInTokenName_renderedVerbatim() throws Exception {
    Tld alpha = createTld("alpha");
    AllocationToken promo = persistToken("promo-100%", ENDED_TRANSITIONS);
    AllocationToken missing = persistToken("missing-%s", ENDED_TRANSITIONS);
    attachDefaultPromoTokens(alpha, promo, missing);
    deleteResource(missing);

    runCommand();
    assertStdoutIs(
        """
        missing-%s,MISSING,[alpha]
        promo-100%,2024-03-27T09:15:30.000Z,[alpha]
        """);
    assertThat(getStderrAsString()).isEmpty();
  }

  @Test
  void testBypassesAllocationTokenCache() throws Exception {
    AllocationToken.setCacheForTest(Optional.of(Duration.ofHours(1)));
    try {
      Tld tld = createTld("alpha");
      AllocationToken token =
          persistToken(
              "cached-promo",
              ImmutableSortedMap.of(START_INSTANT, NOT_STARTED, TWO_HOURS_BEFORE, VALID));
      attachDefaultPromoTokens(tld, token);

      // Warm the static cache while the token is still VALID, then update the DB directly.
      assertThat(
              AllocationToken.get(token.createVKey())
                  .orElseThrow()
                  .getTokenStatusTransitions()
                  .getValueAtTime(NOW))
          .isEqualTo(VALID);
      persistResource(
          token
              .asBuilder()
              .setTokenStatusTransitions(
                  ImmutableSortedMap.of(
                      START_INSTANT,
                      NOT_STARTED,
                      TWO_HOURS_BEFORE,
                      VALID,
                      ONE_HOUR_BEFORE,
                      CANCELLED))
              .build());
      assertThat(
              AllocationToken.get(token.createVKey())
                  .orElseThrow()
                  .getTokenStatusTransitions()
                  .getValueAtTime(NOW))
          .isEqualTo(VALID);

      runCommand();
      assertStdoutIs("cached-promo,2024-03-27T09:15:30.000Z,[alpha]\n");
      assertThat(getStderrAsString()).isEmpty();
    } finally {
      AllocationToken.setCacheForTest(Optional.empty());
    }
  }

  @Test
  void testUnexpectedArgument_throwsParameterException() {
    assertThrows(ParameterException.class, () -> runCommand("--unexpected"));
  }

  private static AllocationToken persistToken(
      String tokenStr, ImmutableSortedMap<Instant, TokenStatus> transitions) {
    return persistToken(tokenStr, ImmutableSet.of("alpha"), transitions);
  }

  private static AllocationToken persistToken(
      String tokenStr,
      ImmutableSet<String> allowedTlds,
      ImmutableSortedMap<Instant, TokenStatus> transitions) {
    return persistResource(
        new AllocationToken.Builder()
            .setToken(tokenStr)
            .setTokenType(DEFAULT_PROMO)
            .setAllowedTlds(allowedTlds)
            .setTokenStatusTransitions(transitions)
            .build());
  }

  private static Tld attachDefaultPromoTokens(Tld tld, AllocationToken... tokens) {
    return persistResource(
        tld.asBuilder()
            .setDefaultPromoTokens(
                Arrays.stream(tokens).map(AllocationToken::createVKey).collect(toImmutableList()))
            .build());
  }
}
