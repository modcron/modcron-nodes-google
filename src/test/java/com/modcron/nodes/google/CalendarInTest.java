// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Context;
import com.modcron.node.Message;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CalendarInTest {
  static final Clock NOW = Clock.fixed(Instant.parse("2026-12-02T10:00:00Z"), ZoneOffset.UTC);

  /** A host whose clock reads {@link #NOW}. */
  static <C extends Record> TestHost<C> host(C config) {
    var h = new TestHost<>(config);
    h.clock = NOW;
    return h;
  }

  FakeGoogle fake;
  FakeCalendar cal;
  CalendarIn node;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    cal = new FakeCalendar(fake);
    node = new CalendarIn(fake.source());
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  static CalendarIn.Config cfg(String mode, String firstRun, boolean cancellations, int minutes) {
    return new CalendarIn.Config("acc", "primary", mode, minutes, 60, firstRun, cancellations);
  }

  static List<String> summaries(TestHost<?> h) {
    return h.emitted.stream()
        .map(e ->
            ((Message) e[1]).payload().get("id").asString()
                + ":"
                + ((Message) e[1]).payload().get("change").asString())
        .toList();
  }

  @Test
  void triggeredByHandItPollsOnceNowAsALoopPollWould() throws Exception {
    cal.put("old", "Old", "2026-12-05T09:00:00Z");
    var h = host(cfg("changes", "from-now", false, 10));
    node.trigger(h, null);
    assertThat(h.emitted).isEmpty();
    cal.put("a", "A", "2026-12-06T09:00:00Z");
    node.trigger(h, null);
    assertThat(summaries(h)).containsExactly("a:created");
    node.pollOnce(h);
    assertThat(h.emitted).hasSize(1);
    assertThatThrownBy(() ->
            node.trigger(h, tools.jackson.databind.node.JsonNodeFactory.instance.stringNode("x")))
        .isInstanceOf(com.modcron.node.NodeError.class)
        .hasMessage("This trigger takes no payload");
  }

  @Test
  void startsFromNowThenSendsCreatedAndUpdatedEventsOnceEach() throws Exception {
    cal.put("old", "Old", "2026-12-05T09:00:00Z");
    var h = host(cfg("changes", "from-now", false, 10));
    node.pollOnce(h);
    assertThat(h.emitted).isEmpty();
    assertThat(h.context(Context.Level.NODE).get(CalendarIn.CURSOR).get("syncToken").asString())
        .isEqualTo("sync-1");

    cal.put("a", "A", "2026-12-06T09:00:00Z");
    cal.put("b", "B", "2026-12-06T10:00:00Z");
    cal.put(
        "old",
        "Old moved",
        "2026-12-05T10:00:00Z",
        "2026-12-01T10:00:00.000Z",
        "2026-12-02T09:00:00.000Z",
        "confirmed");
    node.pollOnce(h);
    assertThat(summaries(h)).containsExactly("old:updated", "a:created", "b:created");
    node.pollOnce(h);
    assertThat(h.emitted).hasSize(3);
    assertThat(((Message) h.emitted.getFirst()[1]).payload().get("calendarId").asString())
        .isEqualTo("primary");
  }

  @Test
  void cancellationsOnlyOnRequest() throws Exception {
    var quiet = host(cfg("changes", "from-now", false, 10));
    var loud = host(cfg("changes", "from-now", true, 10));
    node.pollOnce(quiet);
    node.pollOnce(loud);
    cal.put("x", null, null, "2026-12-01T10:00:00.000Z", "2026-12-02T09:00:00.000Z", "cancelled");
    node.pollOnce(quiet);
    node.pollOnce(loud);
    assertThat(quiet.emitted).isEmpty();
    assertThat(summaries(loud)).containsExactly("x:cancelled");
  }

  @Test
  void firstRunCanSendTheEventsThatAreThere() throws Exception {
    cal.put("a", "A", "2026-12-06T09:00:00Z");
    cal.put("b", "B", "2026-12-06T10:00:00Z");
    cal.put("c", "C", "2026-12-06T11:00:00Z");
    cal.put("over", "Over", "2026-12-01T11:00:00Z");
    cal.put("x", null, null, "2026-12-01T10:00:00.000Z", "2026-12-02T09:00:00.000Z", "cancelled");
    var h = host(cfg("changes", "existing", true, 10));
    h.clock = java.time.Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC);
    node.pollOnce(h);
    assertThat(summaries(h)).containsExactly("a:created", "b:created", "c:created");
    node.pollOnce(h);
    assertThat(h.emitted).hasSize(3);
  }

  /**
   * Google gives no sync token for a list with timeMin or updatedMin, and refuses
   * them next to a token. The fake does the same; the sync lists use none of them.
   */
  @Test
  void theSyncListsUseNoParameterThatGoogleRefusesWithASyncToken() throws Exception {
    var h = host(cfg("changes", "from-now", false, 10));
    node.pollOnce(h);
    cal.put("a", "A", "2026-12-06T09:00:00Z");
    node.pollOnce(h);
    cal.expireBefore = 1000;
    node.pollOnce(h);
    var lists = fake.seen("GET", FakeCalendar.EVENTS);
    assertThat(lists).hasSize(4); // first run, one sync, the 410, the new full sync
    for (var s : lists) {
      assertThat(s.query().keySet()).doesNotContainAnyElementsOf(FakeCalendar.NOT_WITH_SYNC_TOKEN);
      assertThat(s.q("showDeleted")).isEqualTo("true");
    }
    assertThat(lists.get(1).q("syncToken")).isEqualTo("sync-0");
    assertThat(lists.get(3).q("syncToken")).isNull();
    assertThat(h.context(Context.Level.NODE).get(CalendarIn.CURSOR).get("syncToken").asString())
        .isEqualTo("sync-1");
  }

  @Test
  void upcomingIsDecidedLikeTimeMinOnTheEnd() {
    Instant now = Instant.parse("2026-12-03T12:00:00Z");
    var j = tools.jackson.databind.node.JsonNodeFactory.instance;
    var ended = j.objectNode().put("status", "confirmed");
    ended.putObject("end").put("dateTime", "2026-12-03T11:00:00Z");
    var running = j.objectNode().put("status", "confirmed");
    running.putObject("end").put("dateTime", "2026-12-03T13:00:00+01:00");
    var today = j.objectNode().put("status", "confirmed");
    today.putObject("end").put("date", "2026-12-04");
    var series = ended.deepCopy();
    series.putArray("recurrence").add("RRULE:FREQ=WEEKLY");
    var seriesOver = ended.deepCopy();
    seriesOver.putArray("recurrence").add("RRULE:FREQ=WEEKLY;UNTIL=20261130T000000Z");
    var seriesToday = ended.deepCopy();
    seriesToday.putArray("recurrence").add("RRULE:FREQ=DAILY;UNTIL=20261203");
    var cancelled = running.deepCopy().put("status", "cancelled");
    assertThat(CalendarIn.upcoming(ended, now, ZoneOffset.UTC)).isFalse();
    assertThat(CalendarIn.upcoming(running, now, ZoneOffset.UTC)).isFalse();
    assertThat(CalendarIn.upcoming(today, now, ZoneOffset.UTC)).isTrue();
    assertThat(CalendarIn.upcoming(series, now, ZoneOffset.UTC)).isTrue();
    assertThat(CalendarIn.upcoming(seriesOver, now, ZoneOffset.UTC)).isFalse();
    assertThat(CalendarIn.upcoming(seriesToday, now, ZoneOffset.UTC)).isTrue();
    assertThat(CalendarIn.upcoming(cancelled, now, ZoneOffset.UTC)).isFalse();
  }

  /**
   * A whole-day date and an UNTIL without a Z are in the calendar's (or the
   * event's) time zone, not UTC.
   */
  @Test
  void wholeDaysAndUntilWithoutZAreInTheCalendarsTimeZone() {
    var j = tools.jackson.databind.node.JsonNodeFactory.instance;
    var tokyo = java.time.ZoneId.of("Asia/Tokyo"); // UTC+9
    var la = java.time.ZoneId.of("America/Los_Angeles"); // UTC-8 in December
    // A whole day ending 4 Dec (exclusive), checked at 3 Dec 20:00 UTC.
    Instant now = Instant.parse("2026-12-03T20:00:00Z");
    var dayTo4th = j.objectNode().put("status", "confirmed");
    dayTo4th.putObject("end").put("date", "2026-12-04");
    // In Tokyo the 4th began at 3 Dec 15:00 UTC: over. In UTC it is not.
    assertThat(CalendarIn.upcoming(dayTo4th, now, tokyo)).isFalse();
    assertThat(CalendarIn.upcoming(dayTo4th, now, ZoneOffset.UTC)).isTrue();
    // A daily series until 3 Dec (a date: up to the end of that day), checked at 4 Dec 02:00 UTC.
    Instant later = Instant.parse("2026-12-04T02:00:00Z");
    var series = j.objectNode().put("status", "confirmed");
    series.putObject("start").put("dateTime", "2026-12-01T09:00:00-08:00");
    series.putObject("end").put("dateTime", "2026-12-01T10:00:00-08:00");
    series.putArray("recurrence").add("RRULE:FREQ=DAILY;UNTIL=20261203");
    // The 3rd ends 4 Dec 08:00 UTC in Los Angeles: not over at 02:00 UTC. In UTC it would be.
    assertThat(CalendarIn.upcoming(series, later, la)).isTrue();
    assertThat(CalendarIn.upcoming(series, later, ZoneOffset.UTC)).isFalse();
    // The event's own time zone wins over the calendar's.
    ((tools.jackson.databind.node.ObjectNode) series.get("start"))
        .put("timeZone", "America/Los_Angeles");
    assertThat(CalendarIn.upcoming(series, later, ZoneOffset.UTC)).isTrue();
    // An UNTIL without Z is local time too.
    var local = series.deepCopy();
    local.putArray("recurrence").add("RRULE:FREQ=DAILY;UNTIL=20261203T200000");
    assertThat(CalendarIn.upcoming(local, later, la)).isTrue(); // 4 Dec 04:00 UTC
    var utc = series.deepCopy();
    utc.putArray("recurrence").add("RRULE:FREQ=DAILY;UNTIL=20261203T200000Z");
    assertThat(CalendarIn.upcoming(utc, later, la)).isFalse();
  }

  @Test
  void aRefusedRequestAtTheSameSyncTokenNeverStopsTheTrigger() throws Exception {
    var h = host(cfg("changes", "from-now", false, 10));
    h.recordFailures = true;
    node.tick(h);
    fake.on(
        "GET",
        FakeCalendar.EVENTS,
        s -> FakeGoogle.Answer.error(400, "FAILED_PRECONDITION", "later"));
    for (int i = 0; i < 2 * PollingTrigger.GIVE_UP_AFTER; i++) {
      node.tick(h);
      h.advance(PollingTrigger.MAX_OPERATOR_WAIT);
    }
    assertThat(h.failures).isEmpty();
    assertThat(h.alarm).startsWith("Google refuses what this node asks for");
    assertThat(h.logLines)
        .anyMatch(
            l ->
                l.startsWith(
                    "warn: Polling Google failed at the saved sync token of calendar primary"
                        + " (…sync-0) (try 10,"));
  }

  @Test
  void aRestartKeepsTheSyncToken() throws Exception {
    var h = host(cfg("changes", "from-now", false, 10));
    node.pollOnce(h);
    cal.put("a", "A", "2026-12-06T09:00:00Z");
    new CalendarIn(fake.source()).pollOnce(h);
    assertThat(summaries(h)).containsExactly("a:created");
  }

  @Test
  void aGoneSyncTokenResyncsAndSendsWhatChangedSinceTheLastPoll() throws Exception {
    var h = host(cfg("changes", "from-now", false, 10));
    node.pollOnce(h);
    cal.put("seen", "Seen", "2026-12-06T09:00:00Z");
    node.pollOnce(h);
    assertThat(h.emitted).hasSize(1);
    // The time of the last poll is set so the "updated" times below are after it.
    var cursor = h.context(Context.Level.NODE).get(CalendarIn.CURSOR).deepCopy();
    ((tools.jackson.databind.node.ObjectNode) cursor)
        .put("polledAt", Instant.parse("2026-12-02T09:30:00Z").toEpochMilli());
    h.context(Context.Level.NODE).set(CalendarIn.CURSOR, cursor);
    cal.put(
        "missed",
        "Missed",
        "2026-12-07T09:00:00Z",
        "2026-12-02T09:40:00.000Z",
        "2026-12-02T09:40:00.000Z",
        "confirmed");
    cal.put("seen", "Seen", "2026-12-06T09:00:00Z");
    cal.expireBefore = 1000;
    node.pollOnce(h);
    assertThat(summaries(h)).containsExactly("seen:created", "missed:created");
    assertThat(h.logLines).anyMatch(l -> l.contains("no longer knows the sync token"));
    // The new token works.
    cal.expireBefore = 0;
    cal.put("later", "Later", "2026-12-08T09:00:00Z");
    node.pollOnce(h);
    assertThat(summaries(h)).contains("later:created").hasSize(3);
  }

  /** The flow backs up after the first of two changed events: the second comes once, later. */
  @Test
  void aBackedUpFlowLosesNoChangedEvent() throws Exception {
    var h = host(cfg("changes", "from-now", false, 10));
    node.pollOnce(h);
    cal.put("a", "A", "2026-12-06T09:00:00Z");
    cal.put("b", "B", "2026-12-06T10:00:00Z");
    h.backUpAfter(1, "the inbox of Output out is closed for want of memory");
    node.tick(h);
    node.tick(h);
    assertThat(summaries(h)).containsExactly("a:created");
    assertThat(h.alarm).startsWith("Polling Google was refused room");
    h.backUpAfter(0, null);
    node.tick(h);
    assertThat(summaries(h)).containsExactly("a:created", "b:created");
    assertThat(h.alarm).isNull();
    node.tick(h);
    assertThat(h.emitted).hasSize(2);
  }

  /** In before-start mode too: an event the flow refused is sent once there is room. */
  @Test
  void aBackedUpFlowLosesNoEventBeforeItStarts() throws Exception {
    cal.put("one", "One", "2026-12-02T10:05:00Z");
    cal.put("two", "Two", "2026-12-02T10:08:00Z");
    var h = host(cfg("before-start", null, false, 10));
    h.backUpAfter(1, "the inbox of Output out is closed for want of memory");
    node.tick(h);
    node.tick(h);
    assertThat(h.emitted).hasSize(1);
    assertThat(h.alarm).startsWith("Polling Google was refused room");
    h.backUpAfter(0, null);
    node.tick(h);
    assertThat(h.emitted).hasSize(2);
    assertThat(h.emitted.stream().map(e -> ((Message) e[1]).payload().get("id").asString()))
        .containsExactlyInAnyOrder("one", "two");
    assertThat(h.alarm).isNull();
    node.tick(h);
    assertThat(h.emitted).hasSize(2);
  }

  @Test
  void beforeStartSendsEachEventOnceWithinTheLeadTime() throws Exception {
    cal.put("soon", "Soon", "2026-12-02T10:08:00Z");
    cal.put("later", "Later", "2026-12-02T12:00:00Z");
    cal.put("started", "Started", "2026-12-02T09:55:00Z");
    var h = host(cfg("before-start", null, false, 10));
    node.pollOnce(h);
    assertThat(h.emitted).hasSize(1);
    var p = ((Message) h.emitted.getFirst()[1]).payload();
    assertThat(p.get("id").asString()).isEqualTo("soon");
    assertThat(p.get("minutesBefore").asInt()).isEqualTo(10);
    assertThat(p.get("startsAt").asString()).isEqualTo("2026-12-02T10:08:00Z");
    node.pollOnce(h);
    assertThat(h.emitted).hasSize(1);
    // The same event moved to another time is sent again.
    cal.put("soon", "Soon", "2026-12-02T10:09:00Z");
    node.pollOnce(h);
    assertThat(h.emitted).hasSize(2);
  }

  @Test
  void eventsSentBefore0_3AreNotSentAgain() throws Exception { // remove after 0.3.0
    cal.put("soon", "Soon", "2026-12-02T10:08:00Z");
    var h = host(cfg("before-start", null, false, 10));
    // What a 0.2 node kept: the same list, under the old key.
    h.context(Context.Level.NODE)
        .set(
            CalendarIn.SENT_BEFORE_START_0_2,
            tools.jackson.databind.node.JsonNodeFactory.instance
                .arrayNode()
                .add("soon@2026-12-02T10:08:00Z"));
    node.pollOnce(h);
    assertThat(h.emitted).isEmpty();
    assertThat(h.context(Context.Level.NODE).get(CalendarIn.SENT_BEFORE_START_0_2)).isNull();
    assertThat(h.context(Context.Level.NODE).get(CalendarIn.SENT_BEFORE_START)).hasSize(1);
  }

  @Test
  void validatesTheModeAndTheInterval() {
    var bad = new CalendarIn.Config("", "primary", "sometimes", 10, 1, null, false);
    assertThat(node.validate(bad, null))
        .extracting(com.modcron.node.Problem::field)
        .containsExactly("pollSeconds", "mode"); // the service is the server's check, said once there
  }
}
