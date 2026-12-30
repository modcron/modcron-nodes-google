// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static com.modcron.nodes.google.Support.blank;

import com.modcron.node.Context;
import com.modcron.node.ContextFull;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.Problem;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "google-calendar-in",
    name = "Google Calendar In",
    category = "google",
    icon = "calendar-bolt",
    description =
        "Sends one message into the flow for each event of a Google Calendar that is created or"
            + " changed (mode 'changes'), or a set time before an event starts (mode"
            + " 'before-start'). In 'changes' mode it asks Google for what changed since a saved"
            + " sync token, so it can poll often and never misses or repeats a change. The payload"
            + " is Google's own event (id, summary, start, end, attendees, status, htmlLink ...)"
            + " plus calendarId and change: created, updated or cancelled (a cancelled event is"
            + " sent only with 'Also send cancellations'). A series of repeating events is one"
            + " event. If Google no longer knows the sync token (answer 410) the node starts a new"
            + " one and also sends the events changed since the last successful poll. The first"
            + " run either sends the upcoming events that are there ('existing') or starts from"
            + " now. In 'before-start' mode, each upcoming single event (repeating events are"
            + " expanded) is sent once, when it is within the chosen number of minutes of its"
            + " start; polling makes it come up to one interval late. The payload then also has"
            + " minutesBefore. Events that have already started, and whole-day events before"
            + " midnight UTC, are not sent. The sync token and the list of events already sent"
            + " are kept in the node context, so a restart carries on where it stopped."
            + PollingTrigger.FAILURES_HELP
            + PollingTrigger.ACCOUNT_HELP
            + " If the account's email address is renamed, the trigger starts afresh once and says"
            + " so."
            + " Can be triggered by hand: runs one poll now, through the same path as a scheduled"
            + " poll; it takes no payload.")
// The engine finds the config type from the interface named here, not through PollingTrigger.
public class CalendarIn extends PollingTrigger<CalendarIn.Config>
    implements TriggerNode<CalendarIn.Config> {
  static final String CURSOR = "calendar.cursor";
  static final String RECENT = "calendar.recent";

  /** The events already sent before their start (key "event id@start"). */
  static final String SENT_BEFORE_START = "calendar.sent-before-start";

  /**
   * Where 0.2 kept them; read once and moved, so nothing is sent twice after an upgrade. Remove
   * after 0.3.0 (this key, its migration in the before-start poll, and its test).
   */
  static final String SENT_BEFORE_START_0_2 = "calendar.fired";

  static final int RECENT_KEEP = 1000;

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "google-account",
              required = true,
              help = Support.SERVICE_HELP)
          String service,
      @Field(
              label = "Calendar",
              kind = FieldKind.TEXT,
              defaultValue = "\"primary\"",
              help = "The calendar id (an e-mail address), or primary for the account's own.")
          String calendarId,
      @Field(
              label = "Send on",
              kind = FieldKind.SELECT,
              options = {"changes", "before-start"},
              defaultValue = "\"changes\"",
              help =
                  "changes: when an event is created, changed or cancelled. before-start: a set"
                      + " time before an event starts.")
          String mode,
      @Field(
              label = "Minutes before the start",
              kind = FieldKind.NUMBER,
              defaultValue = "10",
              showWhen = "mode=before-start",
              help = "How long before an event starts to send it.")
          Integer minutesBefore,
      @Field(
              label = "Poll interval (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              help = "How often to ask Google. At least 5.")
          Integer pollSeconds,
      @Field(
              label = "First run",
              kind = FieldKind.SELECT,
              options = {"from-now", "existing"},
              defaultValue = "\"from-now\"",
              showWhen = "mode=changes",
              help =
                  "from-now: ignore the events that are already there. existing: send the"
                      + " upcoming events that are there once. The same applies when the service is"
                      + " signed in as a different account (starting afresh): from-now skips what"
                      + " happened in between; existing sends the new account's upcoming events"
                      + " again. (before-start mode keeps no place: it carries on with the new"
                      + " account's events.)")
          String firstRun,
      @Field(
              label = "Also send cancellations",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "mode=changes",
              help = "Send a message when an event is cancelled or deleted (status cancelled).")
          Boolean cancellations) {}

  private final ClientSource clients;

  public CalendarIn() {
    this(Accounts.SERVER);
  }

  CalendarIn(ClientSource clients) {
    this.clients = clients;
  }

  @Override
  Duration interval(Config c) {
    return intervalOf(c.pollSeconds());
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> p = new ArrayList<>();
    Problem s = checkSeconds(c.pollSeconds());
    if (s != null) {
      p.add(s);
    }
    if (c.mode() != null && !List.of("changes", "before-start").contains(c.mode())) {
      p.add(Problem.error("mode", "Choose changes or before-start."));
    }
    return p;
  }

  private static String calendarId(Config c) {
    return blank(c.calendarId()) ? "primary" : c.calendarId().strip();
  }

  private static String url(Config c) {
    return Calendar.API + "/calendars/" + Support.enc(calendarId(c)) + "/events";
  }

  @Override
  ClientSource clientSource() {
    return clients;
  }

  /** The id of the primary calendar is the account's (calendar scopes, as the events calls). */
  @Override
  String readAccount(GoogleClient g) throws Exception {
    return g.json(Req.get(Calendar.API + "/calendars/primary").param("fields", "id"))
        .path("id")
        .asString("");
  }

  @Override
  void callWithoutPlace(TriggerHost<Config> host, GoogleClient g) throws Exception {
    g.json(Req.get(url(host.config())).param("maxResults", 1).param("fields", "kind"));
  }

  @Override
  List<String> placeKeys() {
    return List.of(CURSOR, RECENT);
  }

  @Override
  String service(Config c) {
    return c.service();
  }

  @Override
  String place(TriggerHost<Config> host) {
    Config c = host.config();
    if ("before-start".equals(c.mode())) {
      return "the events starting within "
          + Calendar.minutes(c.minutesBefore()).toMinutes()
          + " minutes";
    }
    JsonNode cursor = host.context(Context.Level.NODE).get(CURSOR);
    if (cursor == null || !calendarId(c).equals(cursor.path("calendarId").asString(""))) {
      return "the first run of calendar " + calendarId(c);
    }
    return "the saved sync token of calendar "
        + calendarId(c)
        + " "
        + Support.tail(cursor.path("syncToken").asString(""));
  }

  @Override
  void poll(TriggerHost<Config> host) throws Exception {
    Config c = host.config();
    GoogleClient g = roundClient(host);
    if ("before-start".equals(c.mode())) {
      beforeStart(host, g);
    } else {
      changes(host, g);
    }
  }

  // ------------------------------------------------------------------ changes

  /**
   * A list of every event of the calendar, deleted ones too: the full sync. Google gives a sync
   * token only for a list with none of timeMin, timeMax, updatedMin, orderBy, q, iCalUID and the
   * extended-property filters, and wants the same parameters with the token; so "from now" and
   * "changed since" are decided here, on our side.
   */
  private static Req fullSync(Config c) {
    return Req.get(url(c)).param("showDeleted", "true").param("maxResults", 2500);
  }

  private void changes(TriggerHost<Config> host, GoogleClient g) throws Exception {
    Config c = host.config();
    Context ctx = host.context(Context.Level.NODE);
    String calendar = calendarId(c);
    JsonNode cursor = ctx.get(CURSOR);
    if (cursor == null || !calendar.equals(cursor.path("calendarId").asString(""))) {
      Instant now = host.now();
      Listed l =
          listAll(
              g,
              fullSync(c),
              "existing".equals(c.firstRun())
                  ? (e, zone) -> upcoming(e, now, zone)
                  : (e, zone) -> false);
      emit(host, ctx, l.events);
      save(ctx, l.syncToken, calendar, host.now());
      return;
    }
    Listed l;
    try {
      l =
          listAll(
              g,
              fullSync(c).param("syncToken", cursor.path("syncToken").asString()),
              (e, zone) -> true);
    } catch (GoogleException e) {
      if (e.code() != 410) {
        throw e;
      }
      host.log().warn("Google no longer knows the sync token: starting a new one");
      long since = cursor.path("polledAt").asLong(0);
      Instant from = Instant.ofEpochMilli(since - 60_000);
      Listed fresh = listAll(g, fullSync(c), (x, zone) -> since > 0 && updatedSince(x, from));
      emit(host, ctx, fresh.events);
      save(ctx, fresh.syncToken, calendar, host.now());
      return;
    }
    emit(host, ctx, l.events);
    save(ctx, l.syncToken, calendar, host.now());
  }

  /**
   * As Google's timeMin did: not cancelled, and not over (a series counts until its UNTIL). A
   * whole-day date, and an UNTIL without a Z, are in the event's time zone, or else the calendar's
   * ({@code timeZone} of the list answer), not UTC.
   */
  static boolean upcoming(JsonNode e, Instant now, ZoneId calendarZone) {
    if ("cancelled".equals(e.path("status").asString(""))) {
      return false;
    }
    ZoneId zone = zoneOf(e.path("start"), calendarZone);
    Instant end = timeOf(e.path("end"), zone);
    if (end != null && end.isAfter(now)) {
      return true;
    }
    JsonNode rules = e.path("recurrence");
    if (!rules.isArray() || rules.isEmpty()) {
      return end == null;
    }
    for (JsonNode r : rules) {
      Matcher m = UNTIL.matcher(r.asString(""));
      if (r.asString("").startsWith("RRULE:") && m.find()) {
        Instant until = until(m.group(1), zone);
        return until == null || !until.isBefore(now);
      }
    }
    return true;
  }

  /** The time zone a start names ({@code timeZone}), or the calendar's. */
  private static ZoneId zoneOf(JsonNode start, ZoneId calendarZone) {
    try {
      return start.hasNonNull("timeZone")
          ? ZoneId.of(start.get("timeZone").asString())
          : calendarZone;
    } catch (RuntimeException x) {
      return calendarZone;
    }
  }

  /** The calendar's time zone from a list answer, or UTC if it has none. */
  static ZoneId calendarZone(JsonNode page) {
    try {
      return page.hasNonNull("timeZone")
          ? ZoneId.of(page.get("timeZone").asString())
          : ZoneOffset.UTC;
    } catch (RuntimeException x) {
      return ZoneOffset.UTC;
    }
  }

  private static final Pattern UNTIL = Pattern.compile("UNTIL=([0-9TZ]+)");

  /**
   * The end of an RRULE's UNTIL: a date means up to the end of that day; a date-time ending in Z is
   * UTC, one without is local time in {@code zone}.
   */
  private static Instant until(String v, ZoneId zone) {
    try {
      if (v.length() == 8) {
        return LocalDate.parse(v, DateTimeFormatter.BASIC_ISO_DATE)
            .plusDays(1)
            .atStartOfDay(zone)
            .toInstant();
      }
      LocalDateTime t =
          LocalDateTime.parse(v.replace("Z", ""), DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"));
      return v.endsWith("Z") ? t.toInstant(ZoneOffset.UTC) : t.atZone(zone).toInstant();
    } catch (RuntimeException x) {
      return null;
    }
  }

  private static boolean updatedSince(JsonNode e, Instant from) {
    try {
      return !Instant.parse(e.path("updated").asString()).isBefore(from);
    } catch (RuntimeException x) {
      return true;
    }
  }

  private record Listed(List<JsonNode> events, String syncToken) {}

  /**
   * Every page of a list call, keeping only the events {@code keep} accepts, and the sync token
   * Google gives on the last page.
   */
  private Listed listAll(GoogleClient g, Req first, BiPredicate<JsonNode, ZoneId> keep)
      throws NodeError {
    List<JsonNode> events = new ArrayList<>();
    String token = null;
    String sync = null;
    do {
      checkNotStopped();
      JsonNode page = g.json(token == null ? first : first.withParam("pageToken", token));
      ZoneId zone = calendarZone(page);
      for (JsonNode e : page.path("items")) {
        if (keep.test(e, zone)) {
          events.add(e);
        }
      }
      token = page.path("nextPageToken").asString(null);
      sync = page.path("nextSyncToken").asString(sync);
    } while (token != null);
    if (sync == null) {
      throw new NodeError("Google gave no sync token");
    }
    return new Listed(events, sync);
  }

  private void emit(TriggerHost<Config> host, Context ctx, List<JsonNode> events) {
    boolean cancellations = Boolean.TRUE.equals(host.config().cancellations());
    List<String> recent = recent(ctx, RECENT);
    for (JsonNode e : events) {
      checkNotStopped(); // the ones sent are in the recent list: none is sent twice
      String id = e.path("id").asString("");
      String key = id + "@" + e.path("updated").asString("") + "@" + e.path("status").asString("");
      if (recent.contains(key)) {
        continue;
      }
      String status = e.path("status").asString("confirmed");
      if (status.equals("cancelled") && !cancellations) {
        continue;
      }
      ObjectNode payload = ((ObjectNode) e).deepCopy();
      payload.put("calendarId", calendarId(host.config()));
      payload.put("change", change(e));
      host.emit("out", host.newMessage(payload));
      recent.add(key);
      remember(ctx, RECENT, recent, RECENT_KEEP);
    }
  }

  /** created when the event was made a moment ago, cancelled, else updated. */
  static String change(JsonNode e) {
    if ("cancelled".equals(e.path("status").asString(""))) {
      return "cancelled";
    }
    try {
      Instant created = Instant.parse(e.path("created").asString());
      Instant updated = Instant.parse(e.path("updated").asString());
      return Duration.between(created, updated).abs().compareTo(Duration.ofSeconds(5)) <= 0
          ? "created"
          : "updated";
    } catch (RuntimeException x) {
      return "updated";
    }
  }

  private static void save(Context ctx, String syncToken, String calendar, Instant polledAt) {
    ObjectNode n = Support.obj();
    n.put("syncToken", syncToken);
    n.put("calendarId", calendar);
    n.put("polledAt", polledAt.toEpochMilli());
    ctx.set(CURSOR, n);
  }

  // -------------------------------------------------------------- before start

  private void beforeStart(TriggerHost<Config> host, GoogleClient g) throws Exception {
    Config c = host.config();
    Context ctx = host.context(Context.Level.NODE);
    Instant now = host.now();
    Duration lead = Calendar.minutes(c.minutesBefore());
    Req req =
        Req.get(url(c))
            .param("timeMin", now.toString())
            .param("timeMax", now.plus(lead).toString())
            .param("singleEvents", "true")
            .param("orderBy", "startTime")
            .param("maxResults", 250);
    ArrayNode events = g.pages(req, "items", 0);
    List<String> sent = recent(ctx, SENT_BEFORE_START);
    // Migration from 0.2: remove after 0.3.0.
    if (ctx.get(SENT_BEFORE_START) == null && ctx.get(SENT_BEFORE_START_0_2) != null) {
      sent = recent(ctx, SENT_BEFORE_START_0_2);
      remember(ctx, SENT_BEFORE_START, sent, 500);
      ctx.delete(SENT_BEFORE_START_0_2);
    }
    for (JsonNode e : events) {
      Instant start = startOf(e);
      if (start == null || !start.isAfter(now) || start.isAfter(now.plus(lead))) {
        continue;
      }
      String key = e.path("id").asString("") + "@" + start;
      if (sent.contains(key)) {
        continue;
      }
      ObjectNode payload = ((ObjectNode) e).deepCopy();
      payload.put("calendarId", calendarId(c));
      payload.put("minutesBefore", lead.toMinutes());
      payload.put("startsAt", start.toString());
      host.emit("out", host.newMessage(payload));
      sent.add(key);
      remember(ctx, SENT_BEFORE_START, sent, 500);
    }
  }

  static Instant startOf(JsonNode e) {
    return timeOf(e.path("start"), ZoneOffset.UTC);
  }

  /** The instant of an event's start or end; a whole day starts at midnight in {@code zone}. */
  private static Instant timeOf(JsonNode s, ZoneId zone) {
    try {
      if (s.hasNonNull("dateTime")) {
        return OffsetDateTime.parse(s.get("dateTime").asString()).toInstant();
      }
      if (s.hasNonNull("date")) {
        return LocalDate.parse(s.get("date").asString()).atStartOfDay(zone).toInstant();
      }
    } catch (RuntimeException ignored) {
      // an unreadable start is skipped
    }
    return null;
  }

  // ------------------------------------------------------------------ context

  /**
   * What was sent whose note in node context was refused (the context was full), by key: kept here,
   * so the poll that tries again does not send it twice. In memory only: a reset or restart while
   * the context is still full forgets it (at least once).
   */
  private final java.util.Map<String, List<String>> unsaved = new java.util.HashMap<>();

  @Override
  void placeDropped() {
    unsaved.clear();
  }

  private List<String> recent(Context ctx, String key) {
    List<String> r = new ArrayList<>();
    JsonNode n = ctx.get(key);
    if (n != null && n.isArray()) {
      n.forEach(x -> r.add(x.asString()));
    }
    for (String k : unsaved.getOrDefault(key, List.of())) {
      if (!r.contains(k)) {
        r.add(k);
      }
    }
    return r;
  }

  /**
   * Saves the list; if that is refused (context full) it is kept in memory and the refusal goes on.
   */
  private void remember(Context ctx, String key, List<String> all, int keep) {
    List<String> kept = new ArrayList<>(all.subList(Math.max(0, all.size() - keep), all.size()));
    try {
      ctx.set(key, Support.arr(kept));
      unsaved.remove(key);
    } catch (ContextFull e) {
      unsaved.put(key, kept);
      throw e;
    }
  }
}
