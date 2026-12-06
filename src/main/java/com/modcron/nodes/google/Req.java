// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** One call to a Google API. Immutable; every method returns a changed copy. */
public record Req(
    String method,
    String url,
    Map<String, List<String>> query,
    Map<String, String> headers,
    byte[] body,
    String contentType,
    long maxBytes) {

  /** The most bytes of an answer that are read, unless a call asks for more. */
  public static final long DEFAULT_MAX = 10L * 1024 * 1024;

  /** For a file download, or Gmail's attachments, which Google sends as JSON text. */
  public static final long DOWNLOAD_MAX = 50L * 1024 * 1024;

  public static Req get(String url) {
    return new Req("GET", url, Map.of(), Map.of(), null, null, DEFAULT_MAX);
  }

  public static Req of(String method, String url) {
    return new Req(method, url, Map.of(), Map.of(), null, null, DEFAULT_MAX);
  }

  /** Adds a query parameter. A null or blank value is left out. */
  public Req param(String name, Object value) {
    if (value == null || value.toString().isBlank()) {
      return this;
    }
    Map<String, List<String>> q = new LinkedHashMap<>(query);
    List<String> values = new ArrayList<>(q.getOrDefault(name, List.of()));
    values.add(value.toString());
    q.put(name, values);
    return new Req(method, url, q, headers, body, contentType, maxBytes);
  }

  /** Adds a query parameter that is repeated for each value. */
  public Req params(String name, List<String> values) {
    Req r = this;
    for (String v : values) {
      r = r.param(name, v);
    }
    return r;
  }

  public Req header(String name, String value) {
    Map<String, String> h = new LinkedHashMap<>(headers);
    h.put(name, value);
    return new Req(method, url, query, h, body, contentType, maxBytes);
  }

  /** Replaces a query parameter with one value, or removes it when the value is blank. */
  public Req withParam(String name, Object value) {
    Map<String, List<String>> q = new LinkedHashMap<>(query);
    q.remove(name);
    return new Req(method, url, q, headers, body, contentType, maxBytes).param(name, value);
  }

  public Req json(JsonNode value) {
    return new Req(
        method,
        url,
        query,
        headers,
        value.toString().getBytes(StandardCharsets.UTF_8),
        "application/json; charset=UTF-8",
        maxBytes);
  }

  public Req bytes(String contentType, byte[] data) {
    return new Req(method, url, query, headers, data, contentType, maxBytes);
  }

  /** Allows a bigger answer than the default 10 MB. */
  public Req allowBytes(long max) {
    return new Req(method, url, query, headers, body, contentType, max);
  }
}
