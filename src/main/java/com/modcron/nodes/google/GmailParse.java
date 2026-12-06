// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Turns a Gmail API message resource (format full) into the payload this plugin gives. */
final class GmailParse {
  private GmailParse() {}

  static ObjectNode parse(JsonNode m) {
    ObjectNode out = Support.obj();
    out.put("id", Support.str(m, "id"));
    out.put("threadId", Support.str(m, "threadId"));
    out.set("labelIds", m.has("labelIds") ? m.get("labelIds") : Support.arr());
    out.put("snippet", Support.str(m, "snippet"));
    out.put("historyId", Support.str(m, "historyId"));
    String internal = Support.str(m, "internalDate");
    if (internal != null && internal.matches("\\d+")) {
      out.put("receivedAt", Instant.ofEpochMilli(Long.parseLong(internal)).toString());
    }
    out.put("sizeEstimate", m.path("sizeEstimate").asLong(0));
    JsonNode payload = m.get("payload");
    ObjectNode headers = Support.obj();
    if (payload != null && payload.has("headers")) {
      for (JsonNode h : payload.get("headers")) {
        String name = h.path("name").asString("");
        String key = name.toLowerCase();
        // The first of repeated headers wins; Received lines would otherwise overwrite.
        if (!headers.has(key)) {
          headers.put(key, h.path("value").asString(""));
        }
      }
    }
    out.put("subject", headers.path("subject").asString(""));
    out.put("from", headers.path("from").asString(""));
    String from = headers.path("from").asString("");
    out.put("fromAddress", from.isEmpty() ? "" : Mime.address(from));
    out.put("to", headers.path("to").asString(""));
    out.put("cc", headers.path("cc").asString(""));
    out.put("bcc", headers.path("bcc").asString(""));
    out.put("replyTo", headers.path("reply-to").asString(""));
    out.put("date", headers.path("date").asString(""));
    out.put("messageId", headers.path("message-id").asString(""));
    out.set("headers", headers);

    StringBuilder text = new StringBuilder();
    StringBuilder html = new StringBuilder();
    ArrayNode attachments = Support.arr();
    if (payload != null) {
      walk(payload, text, html, attachments);
    }
    out.put("text", text.toString());
    out.put("html", html.toString());
    out.set("attachments", attachments);
    return out;
  }

  private static void walk(JsonNode part, StringBuilder text, StringBuilder html, ArrayNode atts) {
    String mime = part.path("mimeType").asString("");
    String filename = part.path("filename").asString("");
    JsonNode body = part.path("body");
    if (!filename.isEmpty() || body.hasNonNull("attachmentId")) {
      ObjectNode a = Support.obj();
      a.put("partId", part.path("partId").asString(""));
      a.put("filename", filename);
      a.put("mimeType", mime);
      a.put("size", body.path("size").asLong(0));
      if (body.hasNonNull("attachmentId")) {
        a.put("attachmentId", body.get("attachmentId").asString());
      }
      atts.add(a);
    } else if (body.hasNonNull("data")) {
      String decoded =
          new String(Support.unb64url(body.get("data").asString()), StandardCharsets.UTF_8);
      if (mime.equals("text/plain")) {
        append(text, decoded);
      } else if (mime.equals("text/html")) {
        append(html, decoded);
      }
    }
    if (part.has("parts")) {
      for (JsonNode child : part.get("parts")) {
        walk(child, text, html, atts);
      }
    }
  }

  private static void append(StringBuilder b, String s) {
    if (!b.isEmpty()) {
      b.append("\n");
    }
    b.append(s);
  }

  /** The inline data of a part that has no attachment id (small attachments), or null. */
  static byte[] inlineData(JsonNode message, String partId) {
    JsonNode p = find(message.get("payload"), partId);
    if (p != null && p.path("body").hasNonNull("data")) {
      return Support.unb64url(p.get("body").get("data").asString());
    }
    return null;
  }

  private static JsonNode find(JsonNode part, String partId) {
    if (part == null) {
      return null;
    }
    if (partId.equals(part.path("partId").asString(null))) {
      return part;
    }
    for (JsonNode c : part.path("parts")) {
      JsonNode f = find(c, partId);
      if (f != null) {
        return f;
      }
    }
    return null;
  }
}
