// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A successful answer from a Google API. */
public record Reply(int status, Map<String, List<String>> headers, byte[] body) {
  static final JsonMapper JSON = Json.MAPPER;

  public String text() {
    return new String(body, StandardCharsets.UTF_8);
  }

  /** The body as JSON; an empty body gives an empty object. */
  public JsonNode json() {
    return body.length == 0 ? JSON.createObjectNode() : JSON.readTree(body);
  }

  /** The first value of a header, any case, or null. */
  public String header(String name) {
    for (var e : headers.entrySet()) {
      if (e.getKey() != null && e.getKey().equalsIgnoreCase(name) && !e.getValue().isEmpty()) {
        return e.getValue().getFirst();
      }
    }
    return null;
  }

  public String contentType() {
    return header("content-type");
  }
}
