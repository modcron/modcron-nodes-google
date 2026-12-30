// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static com.modcron.nodes.google.FakeGoogle.Answer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** A small mailbox with a history, served by {@link FakeGoogle} the way Gmail answers. */
class FakeGmail {
  static final JsonMapper J = JsonMapper.builder().build();
  static final String P = "/gmail/v1/users/me";

  final FakeGoogle google;
  final Map<String, ObjectNode> messages = new LinkedHashMap<>();
  final List<ObjectNode> history = new ArrayList<>();
  long historyId = 1000;
  long oldestHistory = 1000;
  int pageSize = 2;
  int counter;
  final List<ObjectNode> labels = new ArrayList<>();

  FakeGmail(FakeGoogle google) {
    this.google = google;
    labels.add(label("INBOX", "INBOX"));
    labels.add(label("Label_7", "Invoices"));
    google.on("GET", P + "/profile", this::profile);
    google.on("GET", P + "/labels", s -> Answer.ok("{\"labels\":" + labels + "}"));
    google.on("GET", P + "/messages", this::list);
    google.on("GET", P + "/messages/[^/]+", this::get);
    google.on("GET", P + "/history", this::history);
  }

  static ObjectNode label(String id, String name) {
    ObjectNode n = J.createObjectNode();
    n.put("id", id);
    n.put("name", name);
    return n;
  }

  /** Adds a message and the history record for it. Returns its id. */
  String add(String from, String subject, String text, String... labelIds) {
    String id = "m" + (++counter);
    ObjectNode m = J.createObjectNode();
    m.put("id", id);
    m.put("threadId", "t" + id);
    ArrayNode l = m.putArray("labelIds");
    for (String x : labelIds) {
      l.add(x);
    }
    m.put("snippet", text);
    m.put("internalDate", String.valueOf(1_700_000_000_000L + counter * 1000L));
    ObjectNode payload = m.putObject("payload");
    payload.put("mimeType", "multipart/alternative");
    ArrayNode h = payload.putArray("headers");
    header(h, "From", from);
    header(h, "To", "me@example.com");
    header(h, "Subject", subject);
    header(h, "Message-ID", "<" + id + "@example.com>");
    ArrayNode parts = payload.putArray("parts");
    part(parts, "text/plain", text);
    part(parts, "text/html", "<p>" + text + "</p>");
    m.put("historyId", String.valueOf(++historyId));
    messages.put(id, m);
    ObjectNode rec = J.createObjectNode();
    rec.put("id", String.valueOf(historyId));
    ObjectNode added = rec.putArray("messagesAdded").addObject();
    ObjectNode ref = added.putObject("message");
    ref.put("id", id);
    ref.put("threadId", "t" + id);
    ref.set("labelIds", l);
    history.add(rec);
    return id;
  }

  /** Adds an attachment part to a message. */
  void attach(String id, String filename, String mime, byte[] data) {
    ArrayNode parts = (ArrayNode) messages.get(id).get("payload").get("parts");
    ObjectNode p = parts.addObject();
    p.put("partId", String.valueOf(parts.size()));
    p.put("mimeType", mime);
    p.put("filename", filename);
    p.putObject("body").put("attachmentId", "att-" + id + "-" + filename).put("size", data.length);
    google.on(
        "GET",
        P + "/messages/" + id + "/attachments/att-" + id + "-" + filename,
        s -> Answer.ok("{\"size\":" + data.length + ",\"data\":\"" + Support.b64url(data) + "\"}"));
  }

  /** Adds a label to an existing message and records it in the history. */
  void labelAdded(String id, String label) {
    ((ArrayNode) messages.get(id).get("labelIds")).add(label);
    ObjectNode rec = J.createObjectNode();
    rec.put("id", String.valueOf(++historyId));
    ObjectNode x = rec.putArray("labelsAdded").addObject();
    x.putObject("message").put("id", id).put("threadId", "t" + id);
    x.putArray("labelIds").add(label);
    history.add(rec);
  }

  private static void header(ArrayNode h, String name, String value) {
    h.addObject().put("name", name).put("value", value);
  }

  private static void part(ArrayNode parts, String mime, String text) {
    ObjectNode p = parts.addObject();
    p.put("partId", String.valueOf(parts.size()));
    p.put("mimeType", mime);
    p.put("filename", "");
    p.putObject("body").put("data", Support.b64url(text.getBytes(StandardCharsets.UTF_8)));
  }

  private boolean matches(ObjectNode m, String q, List<String> labelIds) {
    for (String l : labelIds) {
      boolean has = false;
      for (JsonNode x : m.get("labelIds")) {
        has |= x.asString().equals(l);
      }
      if (!has) {
        return false;
      }
    }
    if (q == null || q.isBlank()) {
      return true;
    }
    String subject = "";
    String from = "";
    for (JsonNode h : m.get("payload").get("headers")) {
      if (h.get("name").asString().equals("Subject")) subject = h.get("value").asString();
      if (h.get("name").asString().equals("From")) from = h.get("value").asString();
    }
    for (String term : q.split(" ")) {
      if (term.startsWith("after:")) {
        long secs = Long.parseLong(term.substring(6));
        if (Long.parseLong(m.get("internalDate").asString()) / 1000 <= secs) return false;
      } else if (term.startsWith("from:")) {
        if (!from.contains(term.substring(5))) return false;
      } else if (!subject.contains(term)) {
        return false;
      }
    }
    return true;
  }

  private Answer list(FakeGoogle.Seen s) {
    List<String> want = s.query().getOrDefault("labelIds", List.of());
    List<ObjectNode> found = new ArrayList<>();
    for (ObjectNode m : new ArrayList<>(messages.values()).reversed()) {
      if (matches(m, s.q("q"), want)) {
        found.add(m);
      }
    }
    int from = s.q("pageToken") == null ? 0 : Integer.parseInt(s.q("pageToken"));
    int size =
        Math.min(pageSize, Integer.parseInt(s.q("maxResults") == null ? "100" : s.q("maxResults")));
    ObjectNode out = J.createObjectNode();
    ArrayNode arr = out.putArray("messages");
    for (int i = from; i < Math.min(found.size(), from + size); i++) {
      arr.addObject()
          .put("id", found.get(i).get("id").asString())
          .put("threadId", found.get(i).get("threadId").asString());
    }
    if (from + size < found.size()) {
      out.put("nextPageToken", String.valueOf(from + size));
    }
    out.put("resultSizeEstimate", found.size());
    return Answer.ok(out.toString());
  }

  Answer get(FakeGoogle.Seen s) {
    String id = s.path().substring(s.path().lastIndexOf('/') + 1);
    ObjectNode m = messages.get(id);
    if (m != null && "metadata".equals(s.q("format"))) { // the headers, no body
      ObjectNode some = m.deepCopy();
      some.putObject("payload").set("headers", m.path("payload").path("headers"));
      return Answer.ok(some.toString());
    }
    return m == null
        ? Answer.error(404, "NOT_FOUND", "Requested entity was not found.")
        : Answer.ok(m.toString());
  }

  Answer profile(FakeGoogle.Seen s) {
    return Answer.ok(
                "{\"emailAddress\":"
                    + J.writeValueAsString(google.account)
                    + ",\"historyId\":\""
                    + historyId
                    + "\"}");
  }

  Answer history(FakeGoogle.Seen s) {
    long start = Long.parseLong(s.q("startHistoryId"));
    if (start < oldestHistory) {
      return Answer.error(404, "NOT_FOUND", "Requested entity was not found.");
    }
    String label = s.q("labelId");
    List<ObjectNode> recs = new ArrayList<>();
    for (ObjectNode r : history) {
      if (Long.parseLong(r.get("id").asString()) <= start) continue;
      ObjectNode copy = r.deepCopy();
      List<String> types = s.query().getOrDefault("historyTypes", List.of());
      if (!types.isEmpty()) {
        for (String t : List.of("messageAdded", "labelAdded")) {
          if (!types.contains(t))
            copy.remove(t.equals("messageAdded") ? "messagesAdded" : "labelsAdded");
        }
        if (!copy.has("messagesAdded") && !copy.has("labelsAdded")) continue;
      }
      if (label != null) {
        filter(copy, "messagesAdded", label, false);
        filter(copy, "labelsAdded", label, true);
        if (!copy.has("messagesAdded") && !copy.has("labelsAdded")) continue;
      }
      recs.add(copy);
    }
    int from = s.q("pageToken") == null ? 0 : Integer.parseInt(s.q("pageToken"));
    ObjectNode out = J.createObjectNode();
    ArrayNode arr = out.putArray("history");
    for (int i = from; i < Math.min(recs.size(), from + pageSize); i++) {
      arr.add(recs.get(i));
    }
    if (arr.isEmpty()) {
      out.remove("history");
    }
    if (from + pageSize < recs.size()) {
      out.put("nextPageToken", String.valueOf(from + pageSize));
    }
    out.put("historyId", String.valueOf(historyId));
    return Answer.ok(out.toString());
  }

  private static void filter(ObjectNode rec, String field, String label, boolean byLabelIds) {
    if (!rec.has(field)) return;
    ArrayNode keep = J.createArrayNode();
    for (JsonNode e : rec.get(field)) {
      JsonNode ids = byLabelIds ? e.get("labelIds") : e.get("message").get("labelIds");
      for (JsonNode l : ids) {
        if (l.asString().equals(label)) {
          keep.add(e);
          break;
        }
      }
    }
    if (keep.isEmpty()) rec.remove(field);
    else rec.set(field, keep);
  }
}
