// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What a trigger does while Google refuses the sign-in: how often it tries, and what ends it. */
class RefusedSignInTest {
  private static final String STOPPED =
      "Google refused the sign-in 5 times. Sign the service 'acc' in again in Settings › Services;"
          + " the trigger then goes on by itself. (Google error 401 UNAUTHENTICATED: no)";
  private static final String REFUSED =
      "The service 'acc' may need signing in again: Google error 401 UNAUTHENTICATED: no";

  private FakeGoogle fake;
  private FakeGmail mail;
  private GmailIn node;

  /** The access tokens Google refuses. */
  private final Set<String> refused = ConcurrentHashMap.newKeySet();

  /** Google answers this status to every call whose token it takes; 0: it works. */
  private volatile int trouble;

  private TestHost<GmailIn.Config> h;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    mail = new FakeGmail(fake);
    node = new GmailIn(fake.source());
    fake.on("GET", FakeGmail.P + "/profile", s -> answer(s, mail::profile));
    fake.on("GET", FakeGmail.P + "/history", s -> answer(s, mail::history));
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  private FakeGoogle.Answer answer(
      FakeGoogle.Seen s, java.util.function.Function<FakeGoogle.Seen, FakeGoogle.Answer> works) {
    if (refused.contains(AccountChangeTest.bearer(s).substring("Bearer ".length()))) {
      return FakeGoogle.Answer.error(401, "UNAUTHENTICATED", "no");
    }
    return trouble == 0 ? works.apply(s) : FakeGoogle.Answer.error(trouble, "X", "later");
  }

  private void started(int seconds) {
    h =
        new TestHost<>(
            new GmailIn.Config("acc", "INBOX", null, seconds, "from-now", 50, false, false));
    h.recordFailures = true;
    fake.token = "secret-1";
    node.tick(h);
    assertThat(h.alarm).isNull();
  }

  /** Whether the next tick, one interval on, calls Google. */
  private boolean polls(int seconds) {
    int before = fake.seen.size();
    h.advance(Duration.ofSeconds(seconds));
    node.tick(h);
    return fake.seen.size() > before;
  }

  /** The seconds, from the first refusal on, at which the trigger calls Google. */
  private List<Integer> tries(int seconds, int ticks) {
    List<Integer> at = new ArrayList<>();
    for (int i = 0; i < ticks; i++) {
      if (polls(seconds)) {
        at.add(i * seconds);
      }
    }
    return at;
  }

  private void stopped() {
    started(60);
    refused.add("secret-1");
    assertThat(tries(60, 23)).hasSize(5);
    assertThat(h.alarm).isEqualTo(STOPPED);
  }

  private long lines(String start) {
    return h.logLines.stream().filter(l -> l.startsWith(start)).count();
  }

  @Test
  void theFiveTriesAreSpreadOverTheTimeTheReleasedVersionWentOnTrying() throws Exception {
    started(60);
    refused.add("secret-1");
    // 1 min, then 6 min 50 s each, at the first tick from then on; no sooner than 21 min 31 s
    assertThat(tries(60, 90)).containsExactly(0, 60, 8 * 60, 15 * 60, 22 * 60);
    assertThat(h.alarm).isEqualTo(STOPPED);
    assertThat(lines("warn: " + REFUSED)).isEqualTo(4);
    assertThat(lines("error: ")).isEqualTo(1);
    assertThat(h.failures).isEmpty();
  }

  @Test
  void atAShortIntervalTooItStopsNoSooner() throws Exception {
    started(10);
    refused.add("secret-1");
    List<Integer> at = tries(10, 200);
    assertThat(at).hasSize(5).startsWith(0, 10);
    assertThat(at.getLast()).isGreaterThanOrEqualTo(16 * 10 + 331);
  }

  @Test
  void aNewSignInBetweenTwoTriesIsTriedAtTheNextTick() throws Exception {
    started(60);
    refused.add("secret-1");
    assertThat(tries(60, 4)).containsExactly(0, 60);
    mail.add("a@x.com", "meanwhile", "t", "INBOX");
    fake.token = "secret-2";
    assertThat(polls(60)).isTrue();
    assertThat(h.emitted).hasSize(1);
    assertThat(h.alarm).isNull();
  }

  @Test
  void stoppedANewSignInAloneStartsItAgain() throws Exception {
    stopped();
    mail.add("a@x.com", "meanwhile", "t", "INBOX");
    assertThat(tries(60, 30)).isEmpty();
    fake.token = "secret-2";
    assertThat(polls(60)).isTrue();
    assertThat(polls(60)).isTrue();
    assertThat(h.emitted).hasSize(1);
    assertThat(h.alarm).isNull();
    refused.add("secret-2"); // counted from one again
    assertThat(polls(60)).isTrue();
    assertThat(h.alarm).isEqualTo(REFUSED);
  }

  @Test
  void stoppedARenewedTokenThatIsRefusedTooCostsOnePollAndSaysNothingNew() throws Exception {
    stopped();
    long warned = lines("warn: ");
    refused.add("secret-2");
    fake.token = "secret-2";
    assertThat(tries(60, 40)).containsExactly(0);
    assertThat(h.alarm).isEqualTo(STOPPED);
    assertThat(lines("warn: ")).isEqualTo(warned);
    assertThat(lines("error: ")).isEqualTo(1);
    fake.token = "secret-3";
    assertThat(polls(60)).isTrue();
    assertThat(h.alarm).isNull();
  }

  @Test
  void whileCountingARenewedTokenIsTriedAndTheCountStays() throws Exception {
    started(60);
    refused.addAll(List.of("secret-1", "secret-2"));
    assertThat(tries(60, 3)).containsExactly(0, 60);
    fake.token = "secret-2";
    // the renewed token at once, then the others; the 5th is after the span, or there is a 6th
    List<Integer> at = tries(60, 90);
    assertThat(at.getFirst()).isZero();
    assertThat(at.size()).isBetween(3, 4);
    assertThat(3 * 60 + at.getLast()).isGreaterThanOrEqualTo(16 * 60 + 331);
    assertThat(h.alarm).startsWith("Google refused the sign-in ");
  }

  /** The token noted is the one that was refused, not the one the server has by then. */
  @Test
  void aTokenRenewedDuringTheLastPollAndRefusedInItIsNotTriedOnceMore() throws Exception {
    started(60);
    refused.addAll(List.of("secret-1", "secret-2"));
    assertThat(tries(60, 21)).hasSize(4);
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s -> {
          fake.token = "secret-2"; // renewed while the call is under way
          return FakeGoogle.Answer.error(401, "UNAUTHENTICATED", "no");
        });
    assertThat(tries(60, 40)).hasSize(1);
    assertThat(h.alarm).isEqualTo(STOPPED);
  }

  @Test
  void aTokenRenewedRightAfterTheLastRefusalIsStillTried() throws Exception {
    started(60);
    refused.add("secret-1");
    assertThat(tries(60, 22)).hasSize(4);
    int[] calls = {0};
    fake.on(
        "GET",
        FakeGmail.P + "/history",
        s -> {
          if (++calls[0] == 2) { // the second and last call of this poll
            fake.token = "secret-2";
          }
          return answer(s, mail::history);
        });
    assertThat(polls(60)).isTrue();
    assertThat(h.alarm).isEqualTo(STOPPED);
    assertThat(polls(60)).isTrue();
    assertThat(h.alarm).isNull();
  }

  @Test
  void stoppedTheOneTryThatMeetsAnOutageIsMadeAgain() throws Exception {
    stopped();
    fake.token = "secret-2";
    trouble = 503;
    assertThat(polls(60)).isTrue();
    assertThat(h.alarm).contains("no usable answer from Google since");
    refused.add("secret-2");
    assertThat(polls(3600)).isTrue();
    assertThat(h.alarm).isEqualTo(STOPPED);
    assertThat(tries(60, 40)).isEmpty();
    assertThat(lines("error: Google refused the sign-in")).isEqualTo(1);
  }

  @Test
  void stoppedWithNoTokenToBeHadNothingIsSaidOfAnOutage() throws Exception {
    stopped();
    int said = h.logLines.size();
    fake.noToken = true;
    assertThat(tries(60, 10)).isEmpty();
    assertThat(h.alarm).isEqualTo(STOPPED);
    assertThat(h.logLines).hasSize(said);
    fake.noToken = false;
    fake.token = "secret-2";
    assertThat(polls(60)).isTrue();
    assertThat(h.alarm).isNull();
    assertThat(h.logLines).noneMatch(l -> l.contains("reached Google again"));
  }

  @Test
  void stoppedAndNotSignedInTheAlarmSaysThatAndASignInStartsIt() throws Exception {
    stopped();
    fake.signedOut = true;
    assertThat(tries(60, 10)).isEmpty();
    assertThat(h.alarm).startsWith("Google is not signed in: ");
    fake.signedOut = false; // with the token that was refused
    assertThat(polls(60)).isFalse();
    assertThat(h.alarm).isEqualTo(STOPPED);
    fake.signedOut = true;
    assertThat(polls(60)).isFalse();
    fake.signedOut = false;
    fake.token = "secret-2";
    assertThat(polls(60)).isTrue();
    assertThat(h.alarm).isNull();
  }

  @Test
  void atAnIntervalOf150SecondsItNeverStopsAndTheLogSaysSoOnce() throws Exception {
    started(150);
    refused.add("secret-1");
    assertThat(tries(150, 40)).hasSize(40);
    assertThat(h.alarm)
        .isEqualTo(
            "The sign-in at Google is still being refused; the trigger tries again every 150"
                + " seconds. Sign the service 'acc' in again in Settings › Services. (Google error"
                + " 401 UNAUTHENTICATED: no)");
    assertThat(lines("warn: ")).isEqualTo(1);
    assertThat(lines("error: ")).isZero();
    refused.clear();
    assertThat(polls(150)).isTrue();
    assertThat(h.alarm).isNull();
    assertThat(lines("info: The sign-in at Google is no longer refused")).isEqualTo(1);
  }

  @Test
  void anOutageInBetweenDoesNotStartTheCountAgain() throws Exception {
    started(60);
    refused.add("secret-1");
    assertThat(tries(60, 16)).hasSize(4);
    refused.clear();
    trouble = 503;
    assertThat(polls(420)).isTrue();
    refused.add("secret-1");
    assertThat(polls(3600)).isTrue(); // the 5th refusal
    assertThat(h.alarm).isEqualTo(STOPPED);
  }

  @Test
  void aPollByHandThatWorksEndsTheStop() throws Exception {
    stopped();
    refused.clear();
    assertThat(polls(60)).isFalse(); // the same token: Google is not asked
    node.trigger(h, null);
    assertThat(h.alarm).isNull();
    assertThat(polls(60)).isTrue();
  }

  @Test
  void theAccessTokenIsInNoAlarmAndNoLogLine() throws Exception {
    stopped();
    refused.add("secret-2");
    fake.token = "secret-2";
    polls(60);
    fake.token = "secret-3";
    polls(60);
    assertThat(h.logLines).noneMatch(l -> l.contains("secret-"));
    assertThat(h.alarms).noneMatch(a -> a.contains("secret-"));
  }

  /** A disable ends an alarm, so every poll raises it; each spell has its warn line. */
  @Test
  void notSignedInTheAlarmComesBackAndEverySpellIsSaid() throws Exception {
    started(60);
    for (int spell = 1; spell <= 2; spell++) {
      fake.signedOut = true;
      polls(60);
      h.alarm = null;
      polls(60);
      assertThat(h.alarm).startsWith("Google is not signed in: ");
      assertThat(lines("warn: Google is not signed in: ")).isEqualTo(spell);
      fake.signedOut = false;
      polls(60);
      assertThat(h.alarm).isNull();
    }
  }

  @Test
  void theReleasedSpanAndTheWaits() {
    assertThat(ReleasedSpan.of(Duration.ofSeconds(5))).isEqualTo(Duration.ofSeconds(411));
    assertThat(ReleasedSpan.of(Duration.ofSeconds(10))).isEqualTo(Duration.ofSeconds(491));
    assertThat(ReleasedSpan.of(Duration.ofSeconds(60))).isEqualTo(Duration.ofSeconds(1291));
    assertThat(ReleasedSpan.ends(Duration.ofSeconds(149))).isTrue();
    assertThat(ReleasedSpan.ends(Duration.ofSeconds(150))).isFalse();
    assertThat(ReleasedSpan.words(Duration.ofSeconds(150))).isEqualTo("150 seconds");
    assertThat(ReleasedSpan.words(Duration.ofMinutes(5))).isEqualTo("5 minutes");
    assertThat(ReleasedSpan.words(Duration.ofHours(1))).isEqualTo("hour");
  }
}
