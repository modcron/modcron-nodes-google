// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Small helpers shared by all the nodes. */
final class Support {
  static final JsonMapper JSON = Json.MAPPER;

  static final String SERVICE_HELP =
      "The Google account service to use (a service of type google-account, signed in).";
  static final String RESULT_HELP =
      "Where the result is written. Must be under payload. 'payload' replaces the whole payload.";
  static final String TEMPLATE = " May use {{path}}.";

  private Support() {}

  static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  /** The text with {{path}} filled in and the ends trimmed; empty when null. */
  static String text(String template, Message in) throws NodeError {
    if (template == null) {
      return "";
    }
    try {
      return Path.render(template, in).strip();
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path in '" + template + "': " + e.getMessage(), e);
    }
  }

  /** Like {@link #text} but keeps the text as it is (for message bodies). */
  static String raw(String template, Message in) throws NodeError {
    if (template == null) {
      return "";
    }
    try {
      return Path.render(template, in);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path in '" + template + "': " + e.getMessage(), e);
    }
  }

  /** A required text field after templating. */
  static String required(String template, Message in, String what) throws NodeError {
    String s = text(template, in);
    if (s.isEmpty()) {
      throw new NodeError("'" + what + "' is empty");
    }
    return s;
  }

  /** Splits a comma or line separated list, after templating. */
  static List<String> list(String template, Message in) throws NodeError {
    List<String> out = new ArrayList<>();
    for (String part : text(template, in).split("[,\\n]")) {
      if (!part.isBlank()) {
        out.add(part.strip());
      }
    }
    return out;
  }

  static Message put(Message in, String resultPath, JsonNode value) throws NodeError {
    String p = blank(resultPath) ? "payload" : resultPath;
    try {
      return Path.parse(p).write(in, value);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Cannot write the result to '" + p + "': " + e.getMessage(), e);
    }
  }

  static ObjectNode obj() {
    return JSON.createObjectNode();
  }

  static ArrayNode arr() {
    return JSON.createArrayNode();
  }

  static ArrayNode arr(List<String> values) {
    ArrayNode a = arr();
    values.forEach(a::add);
    return a;
  }

  static String b64url(byte[] data) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
  }

  static byte[] unb64url(String s) {
    return Base64.getUrlDecoder().decode(s.replace('+', '-').replace('/', '_').strip());
  }

  static String enc(String s) {
    return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8)
        .replace("+", "%20");
  }

  /** A string field of a JSON object, or null. */
  static String str(JsonNode n, String field) {
    JsonNode v = n == null ? null : n.get(field);
    return v == null || v.isNull() ? null : v.asString();
  }

  /** The end of a long token, enough to tell two apart in a log line: "(…abcd1234)". */
  static String tail(String token) {
    return "(…" + token.substring(Math.max(0, token.length() - 8)) + ")";
  }
}
