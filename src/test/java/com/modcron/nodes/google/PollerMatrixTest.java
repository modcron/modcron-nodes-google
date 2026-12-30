// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.LogLine;
import com.modcron.engine.NodeReport;
import com.modcron.node.Context;
import com.modcron.node.NodeStatus;
import com.modcron.node.NodeType;
import com.modcron.nodes.google.FakeGoogle.Answer;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The error matrix of the Google pollers in a real engine (NodeHarness): for each
 * error on the cursor call, what the trigger shows while it lasts and whether it recovers when it
 * clears. Time is the harness's clock: each poll is one interval of {@link #ADVANCE}.
 */
class PollerMatrixTest {

  /** One fake per service name, so the cases can run at once. */
  static final Map<String, FakeGoogle> FAKES = new ConcurrentHashMap<>();

  static final ClientSource SOURCE =
      new ClientSource() {
        @Override
        public GoogleClient client(com.modcron.node.NodeHost<?> host, String service) {
          return TestHttp.google(
              Accounts.tokens(host, service), FAKES.get(service).base(), 3, ms -> {});
        }

        @Override
        public GoogleClient client(
            com.modcron.node.NodeHost<?> host,
            String service,
            GoogleClient.Sleeper wait,
            TokenSource tokens) {
          return TestHttp.google(tokens, FAKES.get(service).base(), 3, ms -> {});
        }
      };

  @NodeType(id = "t-gmail-in", name = "t", category = "triggers")
  public static class TGmailIn extends GmailIn {
    public TGmailIn() {
      super(SOURCE);
    }

    @Override
    public void start(com.modcron.node.TriggerHost<GmailIn.Config> host) {
      super.start(PollTicks.patient(host));
    }
  }

  @NodeType(id = "t-calendar-in", name = "t", category = "triggers")
  public static class TCalendarIn extends CalendarIn {
    public TCalendarIn() {
      super(SOURCE);
    }

    @Override
    public void start(com.modcron.node.TriggerHost<CalendarIn.Config> host) {
      super.start(PollTicks.patient(host));
    }
  }

  @NodeType(id = "t-drive-in", name = "t", category = "triggers")
  public static class TDriveIn extends DriveIn {
    public TDriveIn() {
      super(SOURCE);
    }

    @Override
    public void start(com.modcron.node.TriggerHost<DriveIn.Config> host) {
      super.start(PollTicks.patient(host));
    }
  }

  static final Instant T0 = Instant.parse("2026-12-03T00:00:00Z");
  static final Duration ADVANCE = Duration.ofSeconds(60);

  /** What a case must show. */
  enum Expect {
    /** Not an error for the trigger (handled): enabled throughout, the new item is sent. */
    HANDLED,
    /** Cannot reach Google: enabled, no crash, the alarm raised; on recovery it ends, item sent. */
    OUTAGE,
    /** An operator must change something: as an outage, in words that say so. */
    OPERATOR,
    /**
     * The sign-in is refused: the alarm at once, no poll after the 5th, no crash; when it clears,
     * a reset starts it again and the alarm ends.
     */
    SIGN_IN,
    /** Not signed in: the alarm at once, no crash, never stops; after a sign-in it goes on by itself. */
    SIGNED_OUT,
    /** Disabled: nothing happens; after enabling, the item is sent. */
    DISABLED,
    /** The first run cannot reach Google: alarm, no crash; when it clears, it starts. */
    FIRST_RUN_OUTAGE
  }

  static final class Case {
    final String trig;
    final String label;
    final Expect expect;
    Function<FakeGoogle.Seen, Answer> cursorError;
    Function<FakeGoogle.Seen, Answer> itemError;
    Function<FakeGoogle.Seen, Answer> startError;
    boolean tokenFails;
    boolean refreshFails;
    boolean disable;

    Case(String trig, String label, Expect expect) {
      this.trig = trig;
      this.label = label;
      this.expect = expect;
    }

    Case cursor(Function<FakeGoogle.Seen, Answer> f) {
      cursorError = f;
      return this;
    }

    Case item(Function<FakeGoogle.Seen, Answer> f) {
      itemError = f;
      return this;
    }

    Case start(Function<FakeGoogle.Seen, Answer> f) {
      startError = f;
      return this;
    }

    Case token() {
      tokenFails = true;
      return this;
    }

    Case refresh() {
      refreshFails = true;
      return this;
    }

    Case disabled() {
      disable = true;
      return this;
    }
  }

  record Outcome(
      Case c,
      NodeReport during,
      boolean alarmDuring,
      String pluginAlarmDuring,
      int emittedDuring,
      NodeReport after,
      boolean alarmAfter,
      List<String> emitted,
      List<String> lines) {
    String row() {
      return String.format(
          "RESULT %-12s %-34s | during: %s crashes=%d alarm=%s emitted=%d | after heal: %s"
              + " alarm=%s emitted=%s | %s",
          c.trig,
          c.label,
          during.status(),
          during.crashes(),
          alarmDuring,
          emittedDuring,
          after.status(),
          alarmAfter,
          emitted,
          String.join(" | ", lines));
    }
  }

  static Function<FakeGoogle.Seen, Answer> st(int code, String status) {
    return s -> Answer.error(code, status, "status " + code);
  }

  static Function<FakeGoogle.Seen, Answer> because403(String reason) {
    return s ->
        Answer.status(
            403,
            "{\"error\":{\"code\":403,\"message\":\"slow down\","
                + "\"errors\":[{\"reason\":\""
                + reason
                + "\"}]}}");
  }

  static final String BIG = "x".repeat(11_000_000);

  Outcome run(Case c, int n) throws Exception {
    String svc = "acc" + n;
    AtomicReference<Function<FakeGoogle.Seen, Answer>> cursorErr = new AtomicReference<>();
    AtomicReference<Function<FakeGoogle.Seen, Answer>> itemErr = new AtomicReference<>();
    AtomicReference<Function<FakeGoogle.Seen, Answer>> startErr =
        new AtomicReference<>(c.startError);
    try (FakeGoogle fake = new FakeGoogle()) {
      FAKES.put(svc, fake);
      String p = FakeGmail.P;
      // Gmail: history id 100 at first; mail new1 arrives (history 101) after the first run.
      long[] hid = {100};
      fake.on(
          "GET",
          p + "/profile",
          s ->
              startErr.get() != null
                  ? startErr.get().apply(s)
                  : Answer.ok("{\"emailAddress\":\"me@x.com\",\"historyId\":\"" + hid[0] + "\"}"));
      fake.on(
          "GET",
          p + "/history",
          s -> {
            if (cursorErr.get() != null) return cursorErr.get().apply(s);
            long start = Long.parseLong(s.q("startHistoryId"));
            return start < hid[0]
                ? Answer.ok(
                    "{\"history\":[{\"id\":\"101\",\"messagesAdded\":[{\"message\":{\"id\":"
                        + "\"new1\"}}]}],\"historyId\":\""
                        + hid[0]
                        + "\"}")
                : Answer.ok("{\"historyId\":\"" + hid[0] + "\"}");
          });
      fake.on("GET", p + "/messages", s -> Answer.ok("{\"messages\":[{\"id\":\"new1\"}]}"));
      fake.on(
          "GET",
          p + "/messages/new1",
          s ->
              itemErr.get() != null
                  ? itemErr.get().apply(s)
                  : Answer.ok(
                      "{\"id\":\"new1\",\"labelIds\":[\"INBOX\"],\"payload\":{\"headers\":[]}}"));
      // Calendar: a full list gives s1 (and new1, which the first run from now does not send);
      // s1 gives new1 and s2.
      String newEvent =
          "{\"id\":\"new1\",\"status\":\"confirmed\",\"updated\":\"2026-12-03T00:00:30Z\"}";
      fake.on(
          "GET",
          "/calendar/v3/calendars/primary/events",
          s -> {
            if (s.q("syncToken") == null) {
              if (startErr.get() != null) return startErr.get().apply(s);
              return Answer.ok(
                  "{\"items\":[" + (hid[0] > 100 ? newEvent : "") + "],\"nextSyncToken\":\"s1\"}");
            }
            if (cursorErr.get() != null) return cursorErr.get().apply(s);
            return s.q("syncToken").equals("s1")
                ? Answer.ok("{\"items\":[" + newEvent + "],\"nextSyncToken\":\"s2\"}")
                : Answer.ok("{\"items\":[],\"nextSyncToken\":\"s2\"}");
          });
      // Drive: 1 -> new1 -> 2
      fake.on(
          "GET",
          "/drive/v3/changes/startPageToken",
          s ->
              startErr.get() != null
                  ? startErr.get().apply(s)
                  : Answer.ok("{\"startPageToken\":\"1\"}"));
      fake.on(
          "GET",
          "/drive/v3/changes",
          s -> {
            if (cursorErr.get() != null) return cursorErr.get().apply(s);
            return s.q("pageToken").equals("1")
                ? Answer.ok(
                    "{\"newStartPageToken\":\"2\",\"changes\":[{\"fileId\":\"new1\",\"file\":"
                        + "{\"id\":\"new1\",\"parents\":[\"p\"]}}]}")
                : Answer.ok("{\"newStartPageToken\":\"2\",\"changes\":[]}");
          });

      Class<?> type =
          switch (c.trig) {
            case "gmail-in" -> TGmailIn.class;
            case "calendar-in" -> TCalendarIn.class;
            default -> TDriveIn.class;
          };
      var b =
          NodeHarness.of(type)
              .config(Map.of("service", svc, "pollSeconds", 60))
              .service(svc, new GoogleAccount("cid", "secret", null))
              .startingAt(T0)
              .accessToken(svc, "tok");
      try (NodeHarness h = b.start()) {
        h.advance(Duration.ZERO); // the poll at start: a tick due at once
        if (c.startError == null) {
          awaitCursor(h);
        } else {
          // Wait for the poll at start to fail before time moves.
          long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
          while (h.logLines().stream().noneMatch(l -> l.level().ordinal() >= 2)
              && System.nanoTime() < end) {
            Thread.sleep(20);
          }
          settle(h);
        }
        hid[0] = 101; // a new item is waiting
        cursorErr.set(c.cursorError);
        itemErr.set(c.itemError);
        if (c.tokenFails) {
          h.accessTokenNeedsSigningIn(svc);
        }
        if (c.refreshFails) {
          h.accessTokenFails(svc, "Refreshing the token failed: connect timed out");
        }
        if (c.disable) {
          h.disable();
        }
        boolean alarmDuring = false;
        String pluginAlarmDuring = null;
        for (int i = 0; i < 7; i++) {
          h.advance(ADVANCE);
          settle(h);
          alarmDuring |= h.alarm() != null;
          // At each poll: the engine's alarm at a crash would hide one the plugin raised before.
          String raised = CrashAlarm.raisedByPlugin(h);
          if (raised != null) {
            pluginAlarmDuring = raised;
          }
        }
        NodeReport during = h.report();
        int emittedDuring = h.received("out").size();
        cursorErr.set(null);
        itemErr.set(null);
        startErr.set(null);
        if (c.tokenFails || c.refreshFails) {
          h.accessToken(svc, "tok");
        }
        if (c.disable) {
          h.enable();
        }
        if (c.expect == Expect.SIGN_IN) {
          h.restart(); // it has given up: only a start of the node polls again
          h.advance(Duration.ZERO);
          settle(h);
        }
        for (int i = 0; i < 3; i++) {
          h.advance(Duration.ofMinutes(15)); // past any back-off
          settle(h);
        }
        NodeReport after = h.report();
        if (System.getProperty("matrix.only") != null) {
          h.logLines().forEach(l -> System.out.println("LOG " + l.level() + " " + l.text()));
        }
        List<String> out =
            h.received("out").stream().map(m -> m.payload().path("id").asString()).toList();
        List<String> lines =
            h.logLines().stream()
                .filter(l -> l.level().ordinal() >= 2)
                .map(l ->
                    l.level()
                        + " "
                        + l.text().replaceAll("\\(\\d+ in a row, \\d+", "(N in a row, N"))
                .distinct()
                .limit(5)
                .map(t -> t.length() > 400 ? t.substring(0, 400) : t)
                .toList();
        return new Outcome(
            c,
            during,
            alarmDuring,
            pluginAlarmDuring,
            emittedDuring,
            after,
            h.alarm() != null,
            out,
            lines);
      }
    } finally {
      FAKES.remove(svc);
    }
  }

  /** Waits until the first run has saved a place. */
  static void awaitCursor(NodeHarness h) throws InterruptedException {
    long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    // The cursor, not the account kept beside it (written first, before the first run's calls).
    while (cursors(h).isEmpty() && System.nanoTime() < end) {
      Thread.sleep(20);
    }
    assertThat(cursors(h)).isNotEmpty();
  }

  static java.util.Set<String> cursors(NodeHarness h) {
    var keys = new java.util.HashSet<>(h.context(Context.Level.NODE).keySet());
    keys.remove(PollingTrigger.ACCOUNT);
    return keys;
  }

  /**
   * Lets a crash restart happen: the engine restarts a failed trigger after 1 s, then 2 s, on real
   * time, and the restarted trigger must be listening again before the next tick.
   */
  static void settle(NodeHarness h) throws InterruptedException {
    long crashes = h.report().crashes();
    Thread.sleep(50);
    PollTicks.awaitNoTickRunning(); // a tick may be given again while the poll at start finishes
    if (h.report().crashes() > crashes || h.report().status() == NodeStatus.SOFT_FAILED) {
      long end = System.nanoTime() + Duration.ofSeconds(6).toNanos();
      while (h.report().status() == NodeStatus.SOFT_FAILED && System.nanoTime() < end) {
        Thread.sleep(50);
      }
      Thread.sleep(200);
    }
  }

  static String levels(List<LogLine> lines) {
    return lines.stream()
        .collect(
            Collectors.groupingBy(
                l -> l.level().name(), java.util.TreeMap::new, Collectors.counting()))
        .toString();
  }

  static List<Case> cases() {
    List<Case> cases = new ArrayList<>();
    for (String t : List.of("gmail-in", "calendar-in", "drive-in")) {
      cases.add(
          new Case(t, "cursor call -> 400", Expect.OPERATOR).cursor(st(400, "INVALID_ARGUMENT")));
      cases.add(
          new Case(t, "cursor call -> 401", Expect.SIGN_IN).cursor(st(401, "UNAUTHENTICATED")));
      cases.add(
          new Case(t, "cursor call -> 403", Expect.OPERATOR).cursor(st(403, "PERMISSION_DENIED")));
      cases.add(
          new Case(t, "cursor call -> 403 rateLimitExceeded", Expect.OUTAGE)
              .cursor(because403("rateLimitExceeded")));
      cases.add(
          new Case(t, "cursor call -> 403 quotaExceeded", Expect.OUTAGE)
              .cursor(because403("quotaExceeded")));
      cases.add(
          new Case(t, "cursor call -> 403, a web page", Expect.OPERATOR)
              .cursor(
                  s -> new Answer(403, "<html>No</html>", Map.of("Content-Type", "text/html"))));
      cases.add(
          new Case(
                  t,
                  "cursor call -> 404",
                  t.equals("gmail-in") ? Expect.HANDLED : Expect.OPERATOR) // Gmail: resync
              .cursor(st(404, "NOT_FOUND")));
      cases.add(
          new Case(
                  t,
                  "cursor call -> 410",
                  t.equals("calendar-in") ? Expect.HANDLED : Expect.OPERATOR) // Calendar: full sync
              .cursor(st(410, "GONE")));
      cases.add(
          new Case(t, "cursor call -> 429", Expect.OUTAGE).cursor(st(429, "RESOURCE_EXHAUSTED")));
      cases.add(new Case(t, "cursor call -> 500", Expect.OUTAGE).cursor(st(500, "INTERNAL")));
      cases.add(new Case(t, "cursor call -> 503", Expect.OUTAGE).cursor(st(503, "UNAVAILABLE")));
      cases.add(
          new Case(t, "cursor call -> 200 over 10 MB", Expect.OUTAGE)
              .cursor(s -> Answer.ok("{\"x\":\"" + BIG + "\"}")));
      cases.add(
          new Case(t, "cursor call -> 200 not JSON", Expect.OUTAGE)
              .cursor(s -> new Answer(200, "<html>", Map.of("Content-Type", "text/html"))));
      cases.add(new Case(t, "token: NeedsSigningIn", Expect.SIGNED_OUT).token());
      cases.add(new Case(t, "token: refresh cannot reach Google", Expect.OUTAGE).refresh());
      cases.add(new Case(t, "disabled while item arrives", Expect.DISABLED).disabled());
      // "first run 403" is left out: NodeHarness refuses a trigger that fails before its start
      // returns, which the poll at start can race. The sign-in rows and
      // a403ForAShortWhileThenHealedEndsEnabledWithTheAlarmClearedAndTheItemSent cover it.
      cases.add(
          new Case(t, "first run 500, then OK", Expect.FIRST_RUN_OUTAGE)
              .start(st(500, "INTERNAL")));
    }
    cases.add(
        new Case("gmail-in", "mail fetch -> 500 (not skipped)", Expect.OUTAGE)
            .item(st(500, "INTERNAL")));
    cases.add(
        new Case("gmail-in", "mail fetch -> 403", Expect.OPERATOR)
            .item(st(403, "PERMISSION_DENIED")));
    return cases;
  }

  @Test
  void everyErrorShowsAndEveryClearedErrorRecovers() throws Exception {
    List<Case> cases = cases();
    String only = System.getProperty("matrix.only");
    if (only != null) {
      cases.removeIf(x -> !(x.trig + " " + x.label).contains(only));
    }
    var pool = Executors.newFixedThreadPool(24);
    List<Future<Outcome>> fs = new ArrayList<>();
    for (int i = 0; i < cases.size(); i++) {
      int n = i;
      fs.add(pool.submit(() -> run(cases.get(n), n)));
    }
    List<Outcome> outcomes = new ArrayList<>();
    for (var f : fs) {
      outcomes.add(f.get());
    }
    pool.shutdown();
    String table = outcomes.stream().map(Outcome::row).collect(Collectors.joining("\n"));
    System.out.println(table);
    java.nio.file.Files.writeString(
        java.nio.file.Path.of("target", "poller-matrix-google.txt"), table + "\n");
    for (Outcome o : outcomes) {
      check(o);
    }
  }

  static void check(Outcome o) {
    String what = o.row();
    NodeReport d = o.during();
    NodeReport a = o.after();
    switch (o.c().expect) {
      case HANDLED -> {
        assertThat(d.crashes()).as(what).isZero();
        assertThat(o.alarmDuring()).as(what).isFalse();
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(o.emitted()).as(what).contains("new1");
      }
      case OUTAGE -> {
        assertThat(d.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(d.crashes()).as(what).isZero();
        assertThat(o.alarmDuring()).as(what).isTrue();
        assertThat(o.emittedDuring()).as(what).isZero();
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(o.alarmAfter()).as(what).isFalse();
        assertThat(o.emitted()).as(what).containsExactly("new1");
      }
      case OPERATOR -> {
        assertThat(d.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(d.crashes()).as(what).isZero();
        assertThat(o.pluginAlarmDuring())
            .as(what)
            .matches("(?s)Google (refused access|refuses what this node asks for): .*Still trying.*");
        assertThat(o.emittedDuring()).as(what).isZero();
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(o.alarmAfter()).as(what).isFalse();
        assertThat(o.emitted()).as(what).containsExactly("new1");
      }
      case SIGN_IN -> {
        assertThat(d.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(d.crashes()).as(what).isZero();
        assertThat(o.pluginAlarmDuring())
            .as(what)
            .startsWith("Polling has stopped: Google refused the sign-in 5 times. Sign the service");
        assertThat(o.emittedDuring()).as(what).isZero();
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(o.alarmAfter()).as(what).isFalse();
        assertThat(o.emitted()).as(what).containsExactly("new1");
      }
      case SIGNED_OUT -> {
        assertThat(d.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(d.crashes()).as(what).isZero();
        assertThat(o.pluginAlarmDuring())
            .as(what)
            .startsWith("Google is not signed in yet: open the service")
            .endsWith("The trigger goes on by itself after that.");
        assertThat(o.emittedDuring()).as(what).isZero();
        assertThat(o.lines()).as(what).noneMatch(l -> l.contains("may need signing in again"));
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(o.alarmAfter()).as(what).isFalse();
        assertThat(o.emitted()).as(what).containsExactly("new1");
      }
      case FIRST_RUN_OUTAGE -> {
        assertThat(d.crashes()).as(what).isZero();
        assertThat(o.alarmDuring()).as(what).isTrue();
        assertThat(o.alarmAfter()).as(what).isFalse();
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        // Gmail In from now sends nothing for mail older than its first run.
        if (!o.c().trig.equals("gmail-in")) {
          assertThat(o.emitted()).as(what).containsExactly("new1");
        }
      }
      case DISABLED -> {
        assertThat(d.status()).as(what).isEqualTo(NodeStatus.DISABLED);
        assertThat(o.emittedDuring()).as(what).isZero();
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(o.emitted()).as(what).containsExactly("new1");
      }
    }
  }

  /**
   * Acceptance test: the cursor call answers 403 for a short while (a consent still
   * coming through at a first sign-in), then heals. Through the engine, the trigger must end
   * ENABLED, with the alarm raised and then cleared, and the waiting item sent.
   */
  @Test
  void a403ForAShortWhileThenHealedEndsEnabledWithTheAlarmClearedAndTheItemSent() throws Exception {
    String svc = "short403";
    AtomicReference<Boolean> forbidden = new AtomicReference<>(false);
    try (FakeGoogle fake = new FakeGoogle()) {
      FAKES.put(svc, fake);
      fake.on(
          "GET", "/drive/v3/changes/startPageToken", s -> Answer.ok("{\"startPageToken\":\"1\"}"));
      fake.on(
          "GET",
          "/drive/v3/changes",
          s -> {
            if (forbidden.get()) return st(403, "PERMISSION_DENIED").apply(s);
            return s.q("pageToken").equals("1")
                ? Answer.ok(
                    "{\"newStartPageToken\":\"2\",\"changes\":[{\"fileId\":\"new1\",\"file\":"
                        + "{\"id\":\"new1\",\"parents\":[\"p\"]}}]}")
                : Answer.ok("{\"newStartPageToken\":\"2\",\"changes\":[]}");
          });
      try (NodeHarness h =
          NodeHarness.of(TDriveIn.class)
              .config(Map.of("service", svc, "pollSeconds", 5))
              .service(svc, new GoogleAccount("cid", "secret", null))
              .startingAt(T0)
              .accessToken(svc, "tok")
              .start()) {
        h.advance(Duration.ZERO); // the poll at start: a tick due at once
        awaitCursor(h);
        forbidden.set(true); // for 5 s: one poll
        int ticks = PollTicks.finished();
        h.advance(Duration.ofSeconds(5));
        PollTicks.awaitFinished(ticks + 1); // its tick, given again if a poll before ran on
        settle(h);
        assertThat(h.alarm()).isNotNull();
        assertThat(h.alarm().text()).startsWith("Google refused access");
        assertThat(h.report().crashes()).isZero();
        forbidden.set(false); // the consent came through
        ticks = PollTicks.finished();
        h.advance(Duration.ofSeconds(5));
        PollTicks.awaitFinished(ticks + 1);
        settle(h);
        assertThat(h.report().status()).isEqualTo(NodeStatus.ENABLED);
        assertThat(h.report().crashes()).isZero();
        assertThat(h.alarm()).isNull();
        assertThat(h.alarmHistory().stream().map(e -> e.kind()))
            .containsExactly("node-alarm", "node-alarm-ended");
        assertThat(h.received("out").stream().map(m -> m.payload().path("id").asString()))
            .containsExactly("new1");
      }
    } finally {
      FAKES.remove(svc);
    }
  }
}
