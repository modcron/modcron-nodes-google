// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.NodeType;
import com.modcron.node.ScheduledRun;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.testing.NodeHarness;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Google pollers run on the engine's schedule, so a disabled one does not call Google. */
class PollingTriggerScheduleTest {

  public record Every(Integer pollSeconds) {}

  /** Counts its polls; emits nothing. */
  @NodeType(id = "test-google-poller", name = "Test poller", category = "google")
  public static class CountingPoller extends PollingTrigger<Every> implements TriggerNode<Every> {
    static final AtomicInteger POLLS = new AtomicInteger();

    /** Its ticks are given again while the poll at start still runs, as a skipped one is lost. */
    @Override
    public void start(TriggerHost<Every> host) {
      super.start(PollTicks.patient(host));
    }

    @Override
    Duration interval(Every c) {
      return intervalOf(c.pollSeconds());
    }

    @Override
    ClientSource clientSource() {
      return AccountOnly.source();
    }

    @Override
    java.util.List<String> placeKeys() {
      return java.util.List.of();
    }

    @Override
    String readAccount(GoogleClient g) {
      return "account-a";
    }

    @Override
    String service(Every c) {

      return "acc";
    }

    @Override
    String place(TriggerHost<Every> host) {
      return "here";
    }

    @Override
    void poll(TriggerHost<Every> host) {
      POLLS.incrementAndGet();
    }
  }

  /** A disabled Google trigger used to go on polling every interval. */
  @Test
  void aDisabledTriggerDoesNotPoll() throws Exception {
    CountingPoller.POLLS.set(0);
    try (NodeHarness h = NodeHarness.of(CountingPoller.class).config(new Every(60)).start()) {
      h.advance(Duration.ZERO); // the poll at start: a tick due at once
      waitFor(1);
      h.advance(Duration.ofSeconds(60));
      waitFor(2);
      h.disable();
      h.advance(Duration.ofMinutes(10));
      Thread.sleep(200);
      assertThat(CountingPoller.POLLS).as("no poll while disabled").hasValue(2);
      // enabling starts a new instance (a disabled trigger is stopped and enable starts it anew),
      // whose first poll comes one interval after the enable, never at once
      h.enable();
      h.advance(Duration.ZERO);
      h.advance(Duration.ofSeconds(59));
      Thread.sleep(200);
      assertThat(CountingPoller.POLLS).as("no poll before an interval after the enable").hasValue(2);
      h.advance(Duration.ofSeconds(1));
      waitFor(3);
      h.advance(Duration.ofSeconds(60));
      waitFor(4);
    }
  }

  /**
   * The poll at start is a tick of the engine's schedule (so inside the engine's call into the
   * node), not a thread of its own: the harness runs a tick due at once only at an advance, on the
   * thread that advances. A server start polls at once again.
   */
  @Test
  void thePollAtStartIsATickOfTheEngineSchedule() throws Exception {
    CountingPoller.POLLS.set(0);
    try (NodeHarness h = NodeHarness.of(CountingPoller.class).config(new Every(60)).start()) {
      Thread.sleep(300);
      assertThat(CountingPoller.POLLS).as("no poll outside the engine's ticks").hasValue(0);
      h.advance(Duration.ZERO);
      assertThat(CountingPoller.POLLS).as("polled within the tick").hasValue(1);
      h.restart();
      h.advance(Duration.ZERO);
      assertThat(CountingPoller.POLLS).as("a server start polls at once").hasValue(2);
    }
  }

  @Test
  void failedPollsBackOffBySkippingTicksAndStopEndsTheTicks() throws Exception {
    var polls = new AtomicInteger();
    var p =
        new PollingTrigger<Every>() {
          @Override
          Duration interval(Every c) {
            return Duration.ofSeconds(5);
          }

          @Override
          ClientSource clientSource() {
            return AccountOnly.source();
          }

          @Override
          java.util.List<String> placeKeys() {
            return java.util.List.of();
          }

          @Override
          String readAccount(GoogleClient g) {
            return "account-a";
          }

          @Override
          String service(Every c) {

            return "acc";
          }

          @Override
          String place(TriggerHost<Every> host) {
            return "here";
          }

          @Override
          void poll(TriggerHost<Every> host) throws GoogleException {
            polls.incrementAndGet();
            throw new GoogleException(400, "FAILED_PRECONDITION", null, "Backend Error");
          }
        };
    var h = new TestHost<>(new Every(5));
    h.recordFailures = true;
    // A clock that stands still: the back-off is judged on it, not on how long a loaded host took.
    h.clock = Clock.fixed(Instant.now(), ZoneOffset.UTC);
    p.start(h);
    // The poll at start runs on its own thread: wait until its failure is handled (its warn line is
    // the last thing it does but for unlocking: a tick then is given again, PollTicks), or the
    // first tick would be skipped.
    awaitFailedPolls(h, 1);
    assertThat(polls).hasValue(1);
    assertThat(h.every).isEqualTo(Duration.ofSeconds(5));
    ScheduledRun run = new ScheduledRun(h.now(), h.now());
    // After the first failure the wait (2 s) is shorter than the interval: the next tick polls.
    PollTicks.whenIdle(h, run);
    assertThat(polls).hasValue(2);
    // After the second (4 s) too; after the third (8 s) the next tick is skipped.
    PollTicks.whenIdle(h, run);
    assertThat(polls).hasValue(3);
    PollTicks.whenIdle(h, run);
    assertThat(polls).hasValue(3);
    assertThat(h.failures).isEmpty();
    assertThat(h.logLines).filteredOn(l -> l.startsWith("warn: Polling Google failed")).hasSize(3);
    p.stop(h);
    assertThat(h.registrationClosed).isTrue();
    h.tick.accept(run);
    assertThat(polls).hasValue(3);
  }

  /** Waits until {@code n} failed polls have been handled (each ends with one warn line). */
  private static void awaitFailedPolls(TestHost<?> h, int n) throws InterruptedException {
    long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (failedPolls(h) < n && System.nanoTime() < end) {
      Thread.sleep(5);
    }
    assertThat(failedPolls(h)).isGreaterThanOrEqualTo(n);
  }

  private static long failedPolls(TestHost<?> h) {
    return h.logLines.stream().filter(l -> l.startsWith("warn: Polling Google failed")).count();
  }

  /** A poller whose place and error the test sets; it fails while {@code error} is set. */
  static final class Scripted extends PollingTrigger<Every> {
    volatile String at = "place 1";

    /** Google's status word of the error; null: the poll works. */
    volatile String error = "FAILED_PRECONDITION";

    @Override
    Duration interval(Every c) {
      return Duration.ofMinutes(10); // longer than any back-off, so every tick polls
    }

    @Override
    ClientSource clientSource() {
      return AccountOnly.source();
    }

    @Override
    java.util.List<String> placeKeys() {
      return java.util.List.of();
    }

    @Override
    String readAccount(GoogleClient g) {
      return "account-a";
    }

    @Override
    String service(Every c) {

      return "acc";
    }

    @Override
    String place(TriggerHost<Every> host) {
      return at;
    }

    @Override
    void poll(TriggerHost<Every> host) throws GoogleException {
      if (error != null) {
        throw new GoogleException(400, error, null, "Request " + System.nanoTime());
      }
    }
  }

  /** Pins what the patient ticks rely on: with no poll running a tick polls, and is not busy. */
  @Test
  void aTickWithNoPollRunningPollsAtOnceAndIsNeverSkippedAsBusy() {
    var p = new Scripted();
    var h = new TestHost<>(new Every(60));
    h.recordFailures = true;
    p.tick(h);
    p.tick(h);
    assertThat(h.logLines).noneMatch(l -> l.equals("debug: " + PollTicks.BUSY));
    assertThat(h.logLines).filteredOn(l -> l.startsWith("warn: Polling Google failed")).hasSize(2);
  }

  @Test
  void theSameErrorAtTheSamePlaceFiveTimesFailsTheTriggerAndStopsIt() {
    var p = new Scripted();
    var h = new TestHost<>(new Every(60));
    h.recordFailures = true;
    for (int i = 1; i < PollingTrigger.GIVE_UP_AFTER; i++) {
      p.tick(h);
    }
    assertThat(h.failures).isEmpty();
    p.tick(h);
    assertThat(h.failures)
        .singleElement()
        .extracting(Throwable::getMessage)
        .asString()
        .startsWith(
            "Polling Google failed 5 times in a row at place 1 with the same error: Google error"
                + " 400 FAILED_PRECONDITION: Request")
        .contains("Polling has stopped; reset or deploy the node to start it again.");
    p.tick(h); // stopped: no more polls, no second failure
    assertThat(h.failures).hasSize(1);
  }

  @Test
  void aSuccessADifferentPlaceOrADifferentErrorStartsTheCountAgain() {
    var p = new Scripted();
    var h = new TestHost<>(new Every(60));
    h.recordFailures = true;
    for (int i = 0; i < 4; i++) p.tick(h);
    p.at = "place 2"; // the place moved on
    for (int i = 0; i < 4; i++) p.tick(h);
    p.error = "OUT_OF_RANGE";
    for (int i = 0; i < 4; i++) p.tick(h);
    p.error = null; // a success
    p.tick(h);
    p.error = "OUT_OF_RANGE";
    for (int i = 0; i < 4; i++) p.tick(h);
    assertThat(h.failures).isEmpty();
    assertThat(h.logLines)
        .anyMatch(l ->
            l.startsWith(
                "warn: Polling Google failed at place 2 (12 in a row, 4 with this error):"
                    + " Google error 400 OUT_OF_RANGE"));
    assertThat(h.logLines.getLast())
        .startsWith(
            "warn: Polling Google failed at place 2 (4 in a row, 4 with this error): Google error"
                + " 400 OUT_OF_RANGE");
  }

  /**
   * A listener gone stale during a reset: its host refuses the alarm and the failure with
   * TriggerDisabled. A failed poll then ends quietly, on a tick and on the poll at start.
   */
  @Test
  void aStaleHostThatRefusesTheAlarmEndsAFailedPollQuietly() throws Exception {
    var p = new Scripted();
    p.error = "ABORTED";
    var h =
        new TestHost<>(new Every(60)) {
          @Override
          public void alarm(String text) {
            throw new com.modcron.node.TriggerDisabled("stale");
          }

          @Override
          public void fail(Throwable cause) {
            throw new com.modcron.node.TriggerDisabled("stale");
          }
        };
    var uncaught = new java.util.concurrent.atomic.AtomicReference<Throwable>();
    for (int i = 0; i < PollingTrigger.GIVE_UP_AFTER + 1; i++) {
      p.tick(h); // stuck, then failed: host.fail refuses too
    }
    Thread t =
        Thread.ofVirtual()
            .uncaughtExceptionHandler((th, e) -> uncaught.set(e))
            .start(() -> p.tick(h));
    t.join();
    assertThat(uncaught.get()).isNull();
  }

  private static void waitFor(int polls) throws InterruptedException {
    long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (CountingPoller.POLLS.get() < polls && System.nanoTime() < end) {
      Thread.sleep(5);
    }
    assertThat(CountingPoller.POLLS).hasValue(polls);
  }
}
