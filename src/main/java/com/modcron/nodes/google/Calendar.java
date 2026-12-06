// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static com.modcron.nodes.google.Support.blank;
import static com.modcron.nodes.google.Support.enc;
import static com.modcron.nodes.google.Support.obj;

import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "google-calendar",
    name = "Google Calendar",
    category = "google",
    icon = "calendar-event",
    simulateSafe = false,
    description =
        "Reads and changes events in Google Calendar with a Google account service. Pick an"
            + " operation: list (events in a range, recurring events expanded into single"
            + " events, in start order), get, create, update (only the fields you fill in are"
            + " changed), delete, quick-add (Google reads a sentence such as 'Lunch with Ann"
            + " tomorrow at noon'), freebusy (busy times of one or more calendars) and calendars"
            + " (the calendars of the account). Times are ISO ('2026-12-03T10:00:00+01:00',"
            + " '2026-12-03T10:00' with a time zone, or '2026-12-03' for a whole day) or 'now',"
            + " 'now+2h', 'now-1d', 'today', 'tomorrow'. The result is written to the result"
            + " path: list gives {events, count}, the others give Google's own event (id,"
            + " summary, start, end, attendees, htmlLink ...), freebusy and calendars Google's"
            + " answer (calendars gives {calendars, count}). Event and calendar ids come from"
            + " paths, such as {{payload.id}}, so nodes chain. Throttling (429, or 403"
            + " rateLimitExceeded) is tried again after 1, 2, 4 ... seconds (at most 30). These go"
            + " to the error output with the message unchanged and an error record made of"
            + " Google's code, status and message (for example 'Google error 404 NOT_FOUND: Not"
            + " Found'): any answer Google refuses; a network failure or the time limit; a"
            + " missing required field; a time that cannot be read. The call really happens, even"
            + " in a preview, so this node is not safe to simulate.")
public class Calendar implements ProcessNode<Calendar.Config> {
  static final String API = "https://www.googleapis.com/calendar/v3";

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "google-account",
              required = true,
              help = Support.SERVICE_HELP)
          String service,
      @Field(
              label = "Operation",
              kind = FieldKind.SELECT,
              required = true,
              options = {
                "list",
                "get",
                "create",
                "update",
                "delete",
                "quick-add",
                "freebusy",
                "calendars"
              },
              defaultValue = "\"list\"",
              help = "What to do. The fields below apply to the operations named in their help.")
          String operation,
      @Field(
              templates = true,
              label = "Calendar",
              kind = FieldKind.TEXT,
              showWhen = "operation!=calendars",
              defaultValue = "\"primary\"",
              help =
                  "The calendar id (an e-mail address), or primary for the account's own."
                      + Support.TEMPLATE)
          String calendarId,
      @Field(
              templates = true,
              label = "From",
              kind = FieldKind.TEXT,
              showWhen = "operation=list|freebusy",
              defaultValue = "\"now\"",
              help =
                  "Start of the range, for list and freebusy: ISO time or date, now, now-1d, today."
                      + " Events that end after it."
                      + Support.TEMPLATE)
          String timeMin,
      @Field(
              templates = true,
              label = "Until",
              kind = FieldKind.TEXT,
              showWhen = "operation=list|freebusy",
              defaultValue = "\"now+7d\"",
              help =
                  "End of the range, for list and freebusy: ISO time or date, now+7d, tomorrow."
                      + " Events that start before it."
                      + Support.TEMPLATE)
          String timeMax,
      @Field(
              templates = true,
              label = "Search text",
              kind = FieldKind.TEXT,
              showWhen = "operation=list",
              help =
                  "Only events with this text in the title, description, place or attendees."
                      + Support.TEMPLATE)
          String query,
      @Field(
              label = "Most events",
              kind = FieldKind.NUMBER,
              defaultValue = "250",
              showWhen = "operation=list",
              help = "How many events at most; more pages are fetched as needed. 0 for all.")
          Integer limit,
      @Field(
              templates = true,
              label = "Event id",
              kind = FieldKind.TEXT,
              showWhen = "operation=get|update|delete",
              defaultValue = "\"{{payload.id}}\"",
              help = "The id of the event. Used by get, update and delete." + Support.TEMPLATE)
          String eventId,
      @Field(
              templates = true,
              label = "Title",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help =
                  "The event's title. Used by create and update (update: empty keeps it)."
                      + Support.TEMPLATE)
          String summary,
      @Field(
              templates = true,
              label = "Start",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help =
                  "Start of the event, for create and update. A date makes a whole-day event."
                      + Support.TEMPLATE)
          String start,
      @Field(
              templates = true,
              label = "End",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help =
                  "End of the event, for create and update. Empty on create: one hour after the"
                      + " start (a whole day for a date). For a whole-day event the end day is not"
                      + " included."
                      + Support.TEMPLATE)
          String end,
      @Field(
              label = "Time zone",
              kind = FieldKind.TEXT,
              showWhen = "operation=list|create|update|freebusy",
              help =
                  "A time zone name such as Europe/Berlin, for times without an offset. Empty:"
                      + " the calendar's own (and UTC for range limits).")
          String timeZone,
      @Field(
              templates = true,
              label = "Place",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help = "Where it is. Used by create and update." + Support.TEMPLATE)
          String location,
      @Field(
              templates = true,
              label = "Description",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=create|update",
              help = "Used by create and update." + Support.TEMPLATE)
          String description,
      @Field(
              templates = true,
              label = "Attendees",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              help =
                  "E-mail addresses, separated by commas. Used by create and update (update:"
                      + " replaces the list when filled)."
                      + Support.TEMPLATE)
          String attendees,
      @Field(
              label = "Add a Google Meet link",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=create",
              help = "Create a video meeting for the event.")
          Boolean addMeet,
      @Field(
              label = "Repeat",
              kind = FieldKind.TEXT,
              showWhen = "operation=create",
              help = "Recurrence rules, one per line, such as RRULE:FREQ=WEEKLY;COUNT=10.")
          String recurrence,
      @Field(
              label = "Send updates to attendees",
              kind = FieldKind.SELECT,
              showWhen = "operation=create|update|delete|quick-add",
              options = {"none", "all", "externalOnly"},
              defaultValue = "\"none\"",
              help = "Whether Google e-mails attendees about create, update, delete and quick-add.")
          String sendUpdates,
      @Field(
              label = "More event fields",
              kind = FieldKind.JSON,
              showWhen = "operation=create|update",
              help =
                  "Optional JSON object merged into the event on create and update, for anything"
                      + " not covered above, for example {\"colorId\": \"5\", \"visibility\":"
                      + " \"private\"}.")
          JsonNode extra,
      @Field(
              templates = true,
              label = "Quick-add text",
              kind = FieldKind.TEXT,
              showWhen = "operation=quick-add",
              help = "A sentence for Google to turn into an event." + Support.TEMPLATE)
          String text,
      @Field(
              templates = true,
              label = "Calendars to check",
              kind = FieldKind.TEXT,
              showWhen = "operation=freebusy",
              help =
                  "Calendar ids separated by commas. Empty: the calendar above." + Support.TEMPLATE)
          String calendars,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Support.RESULT_HELP)
          String resultPath) {}

  static final Set<String> OPERATIONS =
      Set.of("list", "get", "create", "update", "delete", "quick-add", "freebusy", "calendars");

  private final ClientSource clients;

  public Calendar() {
    this(Accounts.SERVER);
  }

  Calendar(ClientSource clients) {
    this.clients = clients;
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> p = new ArrayList<>();
    if (blank(c.service())) {
      p.add(Problem.error("service", "Choose a Google account service."));
    }
    if (blank(c.operation()) || !OPERATIONS.contains(c.operation())) {
      p.add(Problem.error("operation", "Choose an operation."));
    }
    return p;
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String op = blank(c.operation()) ? "list" : c.operation();
    GoogleClient g = clients.client(host, c.service());
    Instant now = host.now(); // "now", "today" in the time fields
    Message out =
        switch (op) {
          case "list" -> list(g, c, in, now);
          case "get" -> put(c, in, g.json(Req.get(event(c, in))));
          case "create" -> create(g, c, in, now);
          case "update" -> update(g, c, in, now);
          case "delete" -> delete(g, c, in);
          case "quick-add" -> quickAdd(g, c, in);
          case "freebusy" -> freeBusy(g, c, in, now);
          case "calendars" -> calendars(g, c, in);
          default -> throw new NodeError("Unknown operation '" + op + "'");
        };
    return Outputs.to("out", out);
  }

  private Message put(Config c, Message in, JsonNode v) throws NodeError {
    return Support.put(in, c.resultPath(), v);
  }

  static String calendar(Config c, Message in) throws NodeError {
    String id = Support.text(c.calendarId(), in);
    return API + "/calendars/" + enc(id.isEmpty() ? "primary" : id);
  }

  private String event(Config c, Message in) throws NodeError {
    return calendar(c, in) + "/events/" + enc(Support.required(c.eventId(), in, "Event id"));
  }

  private Message list(GoogleClient g, Config c, Message in, Instant now) throws NodeError {
    ZoneId zone = TimeSpec.zone(c.timeZone());
    String min = blank(c.timeMin()) ? "now" : Support.text(c.timeMin(), in);
    String max = blank(c.timeMax()) ? "now+7d" : Support.text(c.timeMax(), in);
    int limit = c.limit() == null ? 250 : Math.max(0, c.limit());
    Req req =
        Req.get(calendar(c, in) + "/events")
            .param("timeMin", TimeSpec.parse(min, now, zone, "From").asInstant(zone))
            .param("timeMax", TimeSpec.parse(max, now, zone, "Until").asInstant(zone))
            .param("q", Support.text(c.query(), in))
            .param("singleEvents", "true")
            .param("orderBy", "startTime")
            .param("maxResults", limit == 0 ? 2500 : Math.min(limit, 2500));
    ArrayNode events = g.pages(req, "items", limit);
    ObjectNode r = obj();
    r.set("events", events);
    r.put("count", events.size());
    return put(c, in, r);
  }

  private ObjectNode body(Config c, Message in, boolean creating, Instant now) throws NodeError {
    ObjectNode b = obj();
    String summary = Support.text(c.summary(), in);
    if (!summary.isEmpty()) {
      b.put("summary", summary);
    }
    String location = Support.text(c.location(), in);
    if (!location.isEmpty()) {
      b.put("location", location);
    }
    String description = Support.raw(c.description(), in);
    if (!description.isBlank()) {
      b.put("description", description);
    }
    String tz = blank(c.timeZone()) ? null : c.timeZone().strip();
    ZoneId zone = TimeSpec.zone(tz);
    String startText = Support.text(c.start(), in);
    String endText = Support.text(c.end(), in);
    if (creating && startText.isEmpty()) {
      throw new NodeError("'Start' is empty");
    }
    if (!startText.isEmpty()) {
      TimeSpec.Value s = TimeSpec.parse(startText, now, zone, "Start");
      b.set("start", when(s, tz));
      TimeSpec.Value e;
      if (!endText.isEmpty()) {
        e = TimeSpec.parse(endText, now, zone, "End");
      } else if (creating) {
        e = defaultEnd(s, zone);
      } else {
        e = null;
      }
      if (e != null) {
        b.set("end", when(e, tz));
      }
    } else if (!endText.isEmpty()) {
      b.set("end", when(TimeSpec.parse(endText, now, zone, "End"), tz));
    }
    List<String> attendees = Support.list(c.attendees(), in);
    if (!attendees.isEmpty()) {
      ArrayNode a = b.putArray("attendees");
      attendees.forEach(x -> a.addObject().put("email", x));
    }
    if (creating) {
      List<String> rules = Support.list(c.recurrence(), in);
      if (!rules.isEmpty()) {
        b.set("recurrence", Support.arr(rules));
      }
      if (Boolean.TRUE.equals(c.addMeet())) {
        ObjectNode req = b.putObject("conferenceData").putObject("createRequest");
        req.put("requestId", UUID.randomUUID().toString());
        req.putObject("conferenceSolutionKey").put("type", "hangoutsMeet");
      }
    }
    if (c.extra() != null && c.extra().isObject()) {
      b.setAll((ObjectNode) c.extra());
    }
    return b;
  }

  private static TimeSpec.Value defaultEnd(TimeSpec.Value s, ZoneId zone) {
    if (s.allDay()) {
      return new TimeSpec.Value(
          true, java.time.LocalDate.parse(s.text()).plusDays(1).toString(), false);
    }
    if (s.hasOffset()) {
      return new TimeSpec.Value(
          false,
          java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
              java.time.OffsetDateTime.parse(s.text()).plusHours(1)),
          true);
    }
    return new TimeSpec.Value(
        false,
        java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(
            java.time.LocalDateTime.parse(s.text()).plusHours(1)),
        false);
  }

  private static ObjectNode when(TimeSpec.Value v, String tz) {
    ObjectNode n = obj();
    if (v.allDay()) {
      n.put("date", v.text());
    } else {
      n.put("dateTime", v.text());
      if (tz != null) {
        n.put("timeZone", tz);
      }
    }
    return n;
  }

  private Message create(GoogleClient g, Config c, Message in, Instant now) throws NodeError {
    ObjectNode body = body(c, in, true, now);
    Req req =
        Req.of("POST", calendar(c, in) + "/events")
            .param("sendUpdates", c.sendUpdates())
            .param("conferenceDataVersion", body.has("conferenceData") ? "1" : null)
            .json(body);
    return put(c, in, g.json(req));
  }

  private Message update(GoogleClient g, Config c, Message in, Instant now) throws NodeError {
    ObjectNode body = body(c, in, false, now);
    if (body.isEmpty()) {
      throw new NodeError("Nothing to change: fill in at least one event field");
    }
    Req req = Req.of("PATCH", event(c, in)).param("sendUpdates", c.sendUpdates()).json(body);
    return put(c, in, g.json(req));
  }

  private Message delete(GoogleClient g, Config c, Message in) throws NodeError {
    String id = Support.required(c.eventId(), in, "Event id");
    g.send(Req.of("DELETE", event(c, in)).param("sendUpdates", c.sendUpdates()));
    ObjectNode r = obj();
    r.put("id", id);
    r.put("deleted", true);
    return put(c, in, r);
  }

  private Message quickAdd(GoogleClient g, Config c, Message in) throws NodeError {
    String text = Support.required(c.text(), in, "Quick-add text");
    Req req =
        Req.of("POST", calendar(c, in) + "/events/quickAdd")
            .param("text", text)
            .param("sendUpdates", c.sendUpdates());
    return put(c, in, g.json(req));
  }

  private Message freeBusy(GoogleClient g, Config c, Message in, Instant now) throws NodeError {
    ZoneId zone = TimeSpec.zone(c.timeZone());
    ObjectNode b = obj();
    b.put(
        "timeMin",
        TimeSpec.parse(
                blank(c.timeMin()) ? "now" : Support.text(c.timeMin(), in), now, zone, "From")
            .asInstant(zone));
    b.put(
        "timeMax",
        TimeSpec.parse(
                blank(c.timeMax()) ? "now+7d" : Support.text(c.timeMax(), in), now, zone, "Until")
            .asInstant(zone));
    List<String> ids = Support.list(c.calendars(), in);
    if (ids.isEmpty()) {
      String one = Support.text(c.calendarId(), in);
      ids = List.of(one.isEmpty() ? "primary" : one);
    }
    ArrayNode items = b.putArray("items");
    ids.forEach(i -> items.addObject().put("id", i));
    return put(c, in, g.json(Req.of("POST", API + "/freeBusy").json(b)));
  }

  private Message calendars(GoogleClient g, Config c, Message in) throws NodeError {
    ArrayNode all =
        g.pages(Req.get(API + "/users/me/calendarList").param("maxResults", 250), "items", 0);
    ObjectNode r = obj();
    r.set("calendars", all);
    r.put("count", all.size());
    return put(c, in, r);
  }

  /** Used by Calendar In: how long before a start an event is sent. */
  static Duration minutes(Integer m) {
    return Duration.ofMinutes(m == null ? 10 : Math.max(0, m));
  }
}
