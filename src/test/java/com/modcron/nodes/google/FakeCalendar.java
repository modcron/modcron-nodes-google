// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static com.modcron.nodes.google.FakeGoogle.Answer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** A calendar with sync tokens, served by {@link FakeGoogle} the way Google Calendar answers. */
class FakeCalendar {
  static final JsonMapper J = JsonMapper.builder().build();
  static final String EVENTS = "/calendar/v3/calendars/primary/events";

  final Map<String, ObjectNode> events = new LinkedHashMap<>();
  final Map<String, Integer> version = new LinkedHashMap<>();
  int ver = 0;

  /** Sync tokens below this number are answered with 410. */
  int expireBefore = 0;

  int pageSize = 2;

  FakeCalendar(FakeGoogle google) {
    google.on("GET", EVENTS, this::list);
  }

  /** Adds or replaces an event; times are whole seconds of a made-up clock. */
  ObjectNode put(
      String id, String summary, String start, String created, String updated, String status) {
    ObjectNode e = J.createObjectNode();
    e.put("id", id);
    e.put("status", status);
    e.put("summary", summary);
    e.put("created", created);
    e.put("updated", updated);
    if (start != null) {
      e.putObject("start").put("dateTime", start);
      e.putObject("end").put("dateTime", start);
    }
    events.put(id, e);
    version.put(id, ++ver);
    return e;
  }

  ObjectNode put(String id, String summary, String start) {
    return put(
        id, summary, start, "2026-12-01T10:00:00.000Z", "2026-12-01T10:00:00.000Z", "confirmed");
  }

  /**
   * The parameters Google refuses next to a sync token, and with which a list gives no sync token
   * (events.list, "syncToken"; guides/sync: such a list answers 400).
   */
  static final List<String> NOT_WITH_SYNC_TOKEN =
      List.of(
          "iCalUID",
          "orderBy",
          "privateExtendedProperty",
          "q",
          "sharedExtendedProperty",
          "timeMin",
          "timeMax",
          "updatedMin");

  private Answer list(FakeGoogle.Seen s) {
    int after = -1;
    boolean sync = s.q("syncToken") != null;
    boolean bounded = NOT_WITH_SYNC_TOKEN.stream().anyMatch(p -> s.q(p) != null);
    if (sync && bounded) {
      return Answer.error(400, "INVALID_ARGUMENT", "Invalid sync token parameters.");
    }
    if (sync && "false".equals(s.q("showDeleted"))) {
      return Answer.error(400, "INVALID_ARGUMENT", "showDeleted=false with a sync token.");
    }
    if (sync) {
      after = Integer.parseInt(s.q("syncToken").substring(5));
      if (after < expireBefore) {
        return Answer.error(410, "GONE", "Sync token is no longer valid, a full sync is required.");
      }
    }
    boolean single = "true".equals(s.q("singleEvents"));
    List<ObjectNode> found = new ArrayList<>();
    for (var e : events.entrySet()) {
      ObjectNode ev = e.getValue();
      if (sync && version.get(e.getKey()) <= after) continue;
      if (!sync
          && !"true".equals(s.q("showDeleted"))
          && ev.get("status").asString().equals("cancelled")) continue;
      if (s.q("updatedMin") != null
          && ev.get("updated").asString().compareTo(s.q("updatedMin").replace("Z", ".000Z")) < 0)
        continue;
      if (single && ev.has("start")) {
        String st = ev.get("start").get("dateTime").asString();
        if (s.q("timeMax") != null && st.compareTo(s.q("timeMax")) > 0) continue;
        if (s.q("timeMin") != null && st.compareTo(s.q("timeMin")) < 0) continue;
      }
      found.add(ev);
    }
    int from = s.q("pageToken") == null ? 0 : Integer.parseInt(s.q("pageToken"));
    ObjectNode out = J.createObjectNode();
    ArrayNode items = out.putArray("items");
    for (int i = from; i < Math.min(found.size(), from + pageSize); i++) items.add(found.get(i));
    if (from + pageSize < found.size()) {
      out.put("nextPageToken", String.valueOf(from + pageSize));
    } else if (!bounded) {
      out.put("nextSyncToken", "sync-" + ver);
    }
    return Answer.ok(out.toString());
  }
}
