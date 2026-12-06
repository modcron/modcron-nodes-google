// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class CalendarTest {
  static final JsonMapper J = JsonMapper.builder().build();
  static final Clock NOW = Clock.fixed(Instant.parse("2026-12-02T10:00:00Z"), ZoneOffset.UTC);

  /** A host whose clock reads {@link #NOW}. */
  static <C extends Record> TestHost<C> host(C config) {
    var h = new TestHost<>(config);
    h.clock = NOW;
    return h;
  }
  FakeGoogle fake;
  Calendar node;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    node = new Calendar(fake.source());
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  /** A builder for the many fields. */
  static class B {
    String op,
        calendar,
        min,
        max,
        query,
        eventId = "{{payload.id}}",
        summary,
        start,
        end,
        tz,
        place,
        description,
        attendees,
        recurrence,
        send = "none",
        text,
        calendars,
        result;
    Integer limit;
    Boolean meet = false;
    JsonNode extra;

    B(String op) {
      this.op = op;
    }

    Calendar.Config build() {
      return new Calendar.Config(
          "acc",
          op,
          calendar,
          min,
          max,
          query,
          limit,
          eventId,
          summary,
          start,
          end,
          tz,
          place,
          description,
          attendees,
          meet,
          recurrence,
          send,
          extra,
          text,
          calendars,
          result);
    }
  }

  Message run(Calendar.Config c, String payload) throws Exception {
    var out = node.onMessage(TestMessage.of(payload), host(c));
    return out.emissions().getFirst().message();
  }

  @Test
  void listAsksForTheRangeInSingleEventsAndFollowsPages() throws Exception {
    new FakeCalendar(fake).put("a", "A", "2026-12-03T09:00:00Z");
    var b = new B("list");
    b.min = "today";
    b.max = "now+7d";
    b.limit = 0;
    Message m = run(b.build(), "{}");
    var seen = fake.seen("GET", FakeCalendar.EVENTS).getFirst();
    assertThat(seen.q("timeMin")).isEqualTo("2026-12-02T00:00:00Z");
    assertThat(seen.q("timeMax")).isEqualTo("2026-12-09T10:00:00Z");
    assertThat(seen.q("singleEvents")).isEqualTo("true");
    assertThat(seen.q("orderBy")).isEqualTo("startTime");
    assertThat(m.payload().get("count").asInt()).isEqualTo(1);
  }

  @Test
  void listPagesAndLimit() throws Exception {
    var cal = new FakeCalendar(fake);
    for (int i = 1; i <= 5; i++) cal.put("e" + i, "E" + i, "2026-12-03T0" + i + ":00:00Z");
    var b = new B("list");
    b.limit = 0;
    assertThat(run(b.build(), "{}").payload().get("count").asInt()).isEqualTo(5);
    b.limit = 3;
    assertThat(run(b.build(), "{}").payload().get("count").asInt()).isEqualTo(3);
  }

  @Test
  void createATimedEventWithAnEndOneHourLater() throws Exception {
    fake.on("POST", FakeCalendar.EVENTS, "{\"id\":\"n1\",\"htmlLink\":\"x\"}");
    var b = new B("create");
    b.summary = "Lunch with {{payload.who}}";
    b.start = "2026-12-03T12:00:00+01:00";
    b.attendees = "a@x.com, b@x.com";
    b.send = "all";
    b.tz = "Europe/Berlin";
    b.extra = J.readTree("{\"colorId\":\"5\"}");
    Message m = run(b.build(), "{\"who\":\"Ann\"}");
    assertThat(m.payload().get("id").asString()).isEqualTo("n1");
    var seen = fake.seen("POST", FakeCalendar.EVENTS).getFirst();
    assertThat(seen.q("sendUpdates")).isEqualTo("all");
    JsonNode body = seen.json();
    assertThat(body.get("summary").asString()).isEqualTo("Lunch with Ann");
    assertThat(body.get("start").get("dateTime").asString()).isEqualTo("2026-12-03T12:00:00+01:00");
    assertThat(body.get("end").get("dateTime").asString()).isEqualTo("2026-12-03T13:00:00+01:00");
    assertThat(body.get("start").get("timeZone").asString()).isEqualTo("Europe/Berlin");
    assertThat(body.get("attendees")).hasSize(2);
    assertThat(body.get("colorId").asString()).isEqualTo("5");
  }

  @Test
  void createAWholeDayEventAndAMeetLink() throws Exception {
    fake.on("POST", FakeCalendar.EVENTS, "{\"id\":\"n2\"}");
    var b = new B("create");
    b.summary = "Holiday";
    b.start = "tomorrow";
    b.meet = true;
    b.recurrence = "RRULE:FREQ=YEARLY";
    run(b.build(), "{}");
    var seen = fake.seen("POST", FakeCalendar.EVENTS).getFirst();
    assertThat(seen.q("conferenceDataVersion")).isEqualTo("1");
    JsonNode body = seen.json();
    assertThat(body.get("start").get("date").asString()).isEqualTo("2026-12-03");
    assertThat(body.get("end").get("date").asString()).isEqualTo("2026-12-04");
    assertThat(body.get("recurrence").get(0).asString()).isEqualTo("RRULE:FREQ=YEARLY");
    assertThat(
            body.get("conferenceData")
                .get("createRequest")
                .get("conferenceSolutionKey")
                .get("type")
                .asString())
        .isEqualTo("hangoutsMeet");
  }

  @Test
  void localTimesTakeTheTimeZone() throws Exception {
    fake.on("POST", FakeCalendar.EVENTS, "{\"id\":\"n3\"}");
    var b = new B("create");
    b.start = "2026-12-03T10:00";
    b.end = "2026-12-03T11:30";
    b.tz = "Europe/Berlin";
    run(b.build(), "{}");
    JsonNode body = fake.seen("POST", FakeCalendar.EVENTS).getFirst().json();
    assertThat(body.get("start").toString())
        .isEqualTo("{\"dateTime\":\"2026-12-03T10:00:00\",\"timeZone\":\"Europe/Berlin\"}");
    assertThat(body.get("end").get("dateTime").asString()).isEqualTo("2026-12-03T11:30:00");
  }

  @Test
  void updatePatchesOnlyWhatIsFilledAndGetDeleteUseThePathId() throws Exception {
    fake.on("PATCH", FakeCalendar.EVENTS + "/ev1", "{\"id\":\"ev1\",\"summary\":\"New\"}");
    var b = new B("update");
    b.summary = "New";
    assertThat(run(b.build(), "{\"id\":\"ev1\"}").payload().get("summary").asString())
        .isEqualTo("New");
    assertThat(fake.seen("PATCH", FakeCalendar.EVENTS + "/ev1").getFirst().json().toString())
        .isEqualTo("{\"summary\":\"New\"}");

    assertThatThrownBy(() -> run(new B("update").build(), "{\"id\":\"ev1\"}"))
        .hasMessageContaining("Nothing to change");

    fake.on("GET", FakeCalendar.EVENTS + "/ev1", "{\"id\":\"ev1\"}");
    assertThat(run(new B("get").build(), "{\"id\":\"ev1\"}").payload().get("id").asString())
        .isEqualTo("ev1");

    fake.on(
        "DELETE",
        FakeCalendar.EVENTS + "/ev1",
        s -> new FakeGoogle.Answer(204, "", java.util.Map.of()));
    assertThat(
            run(new B("delete").build(), "{\"id\":\"ev1\"}").payload().get("deleted").asBoolean())
        .isTrue();
  }

  @Test
  void quickAddFreeBusyAndCalendars() throws Exception {
    fake.on("POST", FakeCalendar.EVENTS + "/quickAdd", "{\"id\":\"q1\"}");
    var q = new B("quick-add");
    q.text = "Lunch with {{payload.who}} tomorrow at noon";
    run(q.build(), "{\"who\":\"Ann\"}");
    assertThat(fake.seen("POST", FakeCalendar.EVENTS + "/quickAdd").getFirst().q("text"))
        .isEqualTo("Lunch with Ann tomorrow at noon");

    fake.on("POST", "/calendar/v3/freeBusy", "{\"calendars\":{\"primary\":{\"busy\":[]}}}");
    var f = new B("freebusy");
    f.calendars = "a@x.com, b@x.com";
    f.max = "now+1d";
    run(f.build(), "{}");
    JsonNode body = fake.seen("POST", "/calendar/v3/freeBusy").getFirst().json();
    assertThat(body.get("timeMax").asString()).isEqualTo("2026-12-03T10:00:00Z");
    assertThat(body.get("items")).hasSize(2);

    fake.on(
        "GET",
        "/calendar/v3/users/me/calendarList",
        s ->
            s.q("pageToken") == null
                ? FakeGoogle.Answer.ok("{\"items\":[{\"id\":\"a\"}],\"nextPageToken\":\"2\"}")
                : FakeGoogle.Answer.ok("{\"items\":[{\"id\":\"b\"}]}"));
    assertThat(run(new B("calendars").build(), "{}").payload().get("count").asInt()).isEqualTo(2);
  }

  @Test
  void problemsGoToTheErrorOutputWithGoogleCodeStatusAndMessage() {
    assertThatThrownBy(() -> run(new B("get").build(), "{\"id\":\"missing\"}"))
        .isInstanceOf(GoogleException.class)
        .hasMessageStartingWith("Google error 404 NOT_FOUND");
    var b = new B("create");
    b.start = "next tuesday";
    assertThatThrownBy(() -> run(b.build(), "{}"))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("not a time I understand");
    assertThatThrownBy(() -> run(new B("create").build(), "{}")).hasMessage("'Start' is empty");
    assertThatThrownBy(() -> run(new B("get").build(), "{}")).hasMessage("'Event id' is empty");
  }

  @Test
  void throttlingIsRetried() throws Exception {
    int[] n = {0};
    fake.on(
        "GET",
        "/calendar/v3/users/me/calendarList",
        s ->
            n[0]++ == 0
                ? FakeGoogle.Answer.rate(403, "userRateLimitExceeded")
                : FakeGoogle.Answer.ok("{\"items\":[]}"));
    run(new B("calendars").build(), "{}");
    assertThat(fake.sleeps).containsExactly(1000L);
  }

  @Test
  void timeSpecs() throws Exception {
    var z = ZoneOffset.UTC;
    var now = NOW.instant();
    assertThat(TimeSpec.parse("now-1d", now, z, "x").text()).isEqualTo("2026-12-01T10:00:00Z");
    assertThat(TimeSpec.parse("now+90m", now, z, "x").text()).isEqualTo("2026-12-02T11:30:00Z");
    assertThat(TimeSpec.parse("now+1w", now, z, "x").text()).isEqualTo("2026-12-09T10:00:00Z");
    assertThat(
            TimeSpec.parse("2026-12-05", NOW.instant(), java.time.ZoneId.of("Europe/Berlin"), "x")
                .asInstant(java.time.ZoneId.of("Europe/Berlin")))
        .isEqualTo("2026-12-04T23:00:00Z");
    assertThatThrownBy(() -> TimeSpec.parse("2026-13-45", NOW.instant(), z, "x"))
        .isInstanceOf(NodeError.class);
    assertThatThrownBy(() -> TimeSpec.zone("Mars/Base")).hasMessageContaining("Unknown time zone");
  }
}
