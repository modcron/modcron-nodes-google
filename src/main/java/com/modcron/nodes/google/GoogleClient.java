// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.NodeError;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * Calls Google's REST APIs with the JDK HTTP client. It signs each call with the service's token,
 * repeats a throttled call after a growing wait, and turns an error answer into a {@link
 * GoogleException}. No Google SDK is used.
 *
 * <p>A 401 (Google refused the token, so nothing was done) is tried once more with the token asked
 * for again ({@link TokenSource#invalidate}). A 403 that is not a rate limit is not repeated: a
 * token does not give the account a right or scope it lacks, and a send must not go out twice. The
 * one exception is a trigger's poll token, for which a 403 may mean the service is now signed in as
 * another account ({@link TokenSource#mayRenewForAccessDenied}); it gets the same one more try.
 */
public final class GoogleClient {
  static final JsonMapper JSON = Json.MAPPER;

  /** Waits between two tries; replaced in tests so they do not wait. */
  public interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  private final HttpClient http;

  private static final Set<String> RATE_REASONS =
      Set.of(
          "rateLimitExceeded",
          "userRateLimitExceeded",
          "sharingRateLimitExceeded",
          "RATE_LIMIT_EXCEEDED",
          "quotaExceeded");

  private final TokenSource tokens;
  private final String testBase;
  private final int retries;
  private final Sleeper sleeper;
  private final Duration timeout;

  /**
   * Over {@code http} (see {@link Http}: the server's outbound path).
   *
   * @param testBase if set (tests only), the scheme and host of every call are replaced by this
   *     base, for example {@code http://127.0.0.1:5000}; the path is kept
   */
  GoogleClient(
      HttpClient http,
      TokenSource tokens,
      String testBase,
      int retries,
      Sleeper sleeper,
      Duration timeout) {
    this.http = http;
    this.tokens = tokens;
    this.testBase = testBase;
    this.retries = Math.max(0, retries);
    this.sleeper = sleeper;
    this.timeout = timeout;
  }

  /** The time limit of one try; also how long a download waits for working memory. */
  Duration timeout() {
    return timeout;
  }

  /** Sends the call and returns the answer, or throws {@link GoogleException} or NodeError. */
  public Reply send(Req req) throws NodeError {
    return send(req, null);
  }

  /**
   * How the body of a successful answer is read, when not as it is up to the call's limit: into
   * working memory reserved for it first (see {@link Downloads}).
   */
  interface BodyReader {
    /**
     * Reads the body of {@code length} bytes (-1: not said), at most {@code max}.
     *
     * @throws NodeError in words if it is too large or cannot be read
     */
    byte[] read(java.io.InputStream in, long length, long max) throws IOException, NodeError;
  }

  /**
   * As above, the body of a successful answer read by {@code reader} (an error answer as JSON is,
   * up to {@link Req#DEFAULT_MAX}).
   */
  public Reply send(Req req, BodyReader reader) throws NodeError {
    boolean refreshed = false;
    boolean mayHaveHappened = false;
    int attempt = 0;
    while (true) {
      Raw response = once(req, reader);
      int status = response.status();
      if (status >= 200 && status < 300) {
        return new Reply(status, response.headers(), response.body());
      }
      // A DELETE repeated after a 5xx: the first may have gone through, so "not found" now means
      // it is deleted, as asked.
      if (status == 404 && mayHaveHappened && req.method().equals("DELETE")) {
        return new Reply(204, response.headers(), new byte[0]);
      }
      GoogleException error =
          parseError(status, response.body()).withRetryAfter(retryAfter(response));
      // A 401 (Google refused the token; nothing was done): ask for a current one and try once
      // more. A 403 that is not throttling only for a trigger's poll token, whose current token
      // may be another account's; never for a node, as a send must not go out twice and no token
      // gives the account a right or scope it lacks.
      if (!refreshed
          && (status == 401
              || (status == 403 && !throttled(error) && tokens.mayRenewForAccessDenied()))) {
        refreshed = true;
        tokens.invalidate();
        continue;
      }
      if (attempt < retries && retryable(req, error)) {
        long wait = waitMillis(response, attempt);
        attempt++;
        mayHaveHappened |= status >= 500;
        try {
          sleeper.sleep(wait);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new NodeError("The call was interrupted", e);
        }
        continue;
      }
      if (!repeatable(req) && status >= 500) {
        throw error.mayHaveBeenCarriedOut();
      }
      throw error;
    }
  }

  /**
   * Whether sending the call twice does no more than sending it once. POST and PATCH are not: once
   * Google may have received one, it is never sent again by itself (only a 401, 429 or rate-limit
   * refusal, which says it was not carried out, is repeated).
   */
  static boolean repeatable(Req req) {
    return !req.method().equals("POST") && !req.method().equals("PATCH");
  }

  /**
   * What an answer that cannot be read is told as: nested too deep, or not JSON (with a snippet).
   */
  static NodeError notJson(Reply r, RuntimeException e) {
    if (Json.isTooDeep(e)) {
      return new NodeError("Google's answer is " + Json.TOO_DEEP_TEXT, e);
    }
    return new NodeError("Google's answer is not JSON: " + snippet(r.text()), e);
  }

  /** Sends the call and returns the JSON answer. */
  public JsonNode json(Req req) throws NodeError {
    Reply r = send(req);
    try {
      return r.json();
    } catch (RuntimeException e) {
      throw notJson(r, e);
    }
  }

  /**
   * Gets every page of a list call, following nextPageToken.
   *
   * @param itemsField the array in each answer, such as "messages" or "items"
   * @param limit the most items to return; 0 or less means all
   */
  public ArrayNode pages(Req first, String itemsField, int limit) throws NodeError {
    ArrayNode all = JSON.createArrayNode();
    String token = null;
    do {
      JsonNode page = json(token == null ? first : first.withParam("pageToken", token));
      JsonNode items = page.get(itemsField);
      if (items != null && items.isArray()) {
        for (JsonNode item : items) {
          all.add(item);
          if (limit > 0 && all.size() >= limit) {
            return all;
          }
        }
      }
      JsonNode next = page.get("nextPageToken");
      token = next == null || next.isNull() || next.asString().isBlank() ? null : next.asString();
    } while (token != null);
    return all;
  }

  // ------------------------------------------------------------------ internals

  /** What came back, with the body read up to the limit. */
  private record Raw(int status, Map<String, List<String>> headers, byte[] body) {
    String header(String name) {
      List<String> v = values(headers, name);
      return v.isEmpty() ? null : v.getFirst();
    }
  }

  private static final int MAX_REDIRECTS = 5;

  static final String NOT_CONNECTED = "Could not connect to Google";
  static final String TOO_SLOW = "The call to Google took longer than ";
  static final String CALL_FAILED = "The call to Google failed";

  /** Added to the error of a POST or PATCH whose outcome is not known. */
  static final String MAYBE = "; it may or may not have been carried out";

  private Raw once(Req req, BodyReader reader) throws NodeError {
    URI uri = uri(req);
    if (testBase == null) {
      checkAddress(uri.toString());
    } else if (!trusted(uri)) {
      throw new NodeError(refusal(uri.toString()));
    }
    String token = tokens.accessToken();
    String method = req.method();
    byte[] payload = req.body();
    for (int hop = 0; ; hop++) {
      boolean signed = trusted(uri);
      HttpRequest.Builder b =
          HttpRequest.newBuilder(uri).header("Accept", "application/json");
      if (signed) {
        b.header("Authorization", "Bearer " + token);
      }
      for (var h : req.headers().entrySet()) {
        b.header(h.getKey(), h.getValue());
      }
      if (payload != null
          && req.contentType() != null
          && !req.headers().containsKey("Content-Type")) {
        b.header("Content-Type", req.contentType());
      }
      b.method(
          method,
          payload == null
              ? HttpRequest.BodyPublishers.noBody()
              : HttpRequest.BodyPublishers.ofByteArray(payload));
      Raw raw = exchange(b.build(), req.maxBytes(), repeatable(req), reader);
      String location = raw.header("location");
      boolean redirect =
          raw.status() >= 301 && raw.status() <= 308 && raw.status() != 304 && raw.status() != 306;
      if (!redirect || location == null) {
        return raw;
      }
      if (hop >= MAX_REDIRECTS) {
        throw new NodeError("Google redirected the call more than " + MAX_REDIRECTS + " times");
      }
      URI next = uri.resolve(location);
      boolean secure = "https".equalsIgnoreCase(next.getScheme()) || testBase != null;
      if (!secure) {
        throw new NodeError("Google redirected to an address that is not https: " + origin(next));
      }
      if (raw.status() == 303) {
        method = "GET";
        payload = null;
      }
      uri = next;
    }
  }

  private Raw exchange(HttpRequest request, long max, boolean repeatable, BodyReader reader)
      throws NodeError {
    // No call is repeated after a timeout or a lost connection; for a POST or PATCH say so.
    String maybe = repeatable ? "" : MAYBE;
    try {
      // the time limit bounds the answer's start; the body only has an idle limit
      HttpResponse<java.io.InputStream> r = BodyTime.send(http, request, timeout);
      try (java.io.InputStream in = BodyTime.idle(r.body(), timeout)) {
        if (reader != null && r.statusCode() >= 200 && r.statusCode() < 300) {
          // read into working memory reserved for it first
          long length = r.headers().firstValueAsLong("content-length").orElse(-1);
          return new Raw(r.statusCode(), r.headers().map(), reader.read(in, length, max));
        }
        if (reader != null) {
          max = Req.DEFAULT_MAX; // an error answer or a redirect, never the file: as JSON is
        }
        byte[] body = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, max + 1));
        if (body.length > max) {
          throw new NodeError("The answer is larger than " + (max / (1024 * 1024)) + " MB");
        }
        return new Raw(r.statusCode(), r.headers().map(), body);
      }
    } catch (java.net.http.HttpConnectTimeoutException | java.net.ConnectException e) {
      throw new NoAnswer(NOT_CONNECTED + " (nothing was sent): " + Why.of(e), e);
    } catch (BodyTime.Stalled e) {
      throw new NoAnswer(
          "Google stopped sending the answer: " + e.getMessage() + maybe, e);
    } catch (java.net.http.HttpTimeoutException e) {
      throw new NoAnswer(TOO_SLOW + timeout.toSeconds() + " s" + maybe, e);
    } catch (Downloads.TooLarge e) {
      throw new NodeError(e.getMessage() + maybe, e);
    } catch (IOException e) {
      throw new NoAnswer(CALL_FAILED + maybe + ": " + Why.of(e), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new NodeError("The call was interrupted", e);
    }
  }

  /** Whether the sign-in token may be sent to this address: Google's own, or the test server. */
  private boolean trusted(URI u) {
    if (testBase != null) {
      return u.getRawUserInfo() == null && sameOrigin(u, testBase) && dotSegment(u) == null;
    }
    try {
      checkAddress(u.toString());
      return true;
    } catch (NodeError e) {
      return false;
    }
  }

  /**
   * The one check before the sign-in token is sent, for every Google node: the address must parse,
   * be https on port 443 with no user info, have a host on the allow-list (googleapis.com and its
   * subdomains), and have no {@code .} or {@code ..} path segment (also written {@code %2e}, with
   * {@code ;...} or {@code :...} after it, these also encoded, or between encoded slashes {@code %2f}/{@code %5c}). Used for every
   * signed call, for a redirect before it is signed, for Google API Request's address and for an
   * upload session's address. The error names the address, never the token.
   *
   * @return the parsed address
   */
  static URI checkAddress(String address) throws NodeError {
    URI u;
    try {
      u = new URI(address.strip());
    } catch (java.net.URISyntaxException e) {
      throw new NodeError("Invalid address " + address + ": " + e.getReason(), e);
    }
    String host = u.getHost();
    boolean ok =
        "https".equalsIgnoreCase(u.getScheme())
            && u.getRawUserInfo() == null
            && (u.getPort() == -1 || u.getPort() == 443)
            && host != null
            && (host.equalsIgnoreCase("googleapis.com")
                || host.toLowerCase(java.util.Locale.ROOT).endsWith(".googleapis.com"));
    if (!ok) {
      throw new NodeError(refusal(address));
    }
    String dots = dotSegment(u);
    if (dots != null) {
      throw new BadSetting(
          "The address "
              + address
              + " has a '"
              + dots
              + "' segment; Google API paths never need one");
    }
    return u;
  }

  private static String refusal(String address) {
    return "Refusing to send the sign-in token to "
        + address
        + ": only https addresses under googleapis.com are called";
  }

  /** The first {@code .} or {@code ..} segment of the path (also as {@code %2e}), or null. */
  static String dotSegment(URI u) {
    String path = u.getRawPath() == null ? "" : u.getRawPath();
    // An encoded / or \ (%2f, %5c) or a \ also separates segments for this check: a proxy or
    // server may decode them, so %2f..%2f is a '..' segment. They are not refused outright, as an
    // encoded / is a real part of some ids (a Sheets tab named Q1/Q2 in a range).
    String split = path.replaceAll("(?i)%2f|%5c", "/").replace('\\', '/');
    for (String segment : split.split("/", -1)) {
      // A server may treat what follows ; or : as parameters (/..;/ is ..), also when they are
      // percent-encoded, as it may decode first: compare what is before them.
      String s = segment.replaceAll("(?i)%2e", ".").replaceFirst("(?i)(;|:|%3b|%3a).*", "");
      if (s.equals(".") || s.equals("..")) {
        return s;
      }
    }
    return null;
  }

  static String origin(URI u) {
    int port = u.getPort();
    if (port == -1) {
      port =
          "https".equalsIgnoreCase(u.getScheme())
              ? 443
              : "http".equalsIgnoreCase(u.getScheme()) ? 80 : -1;
    }
    return (u.getScheme() + "://" + u.getHost() + ":" + port).toLowerCase();
  }

  private static boolean sameOrigin(URI u, String base) {
    return base != null && origin(u).equals(origin(URI.create(base)));
  }

  URI uri(Req req) throws NodeError {
    StringBuilder s = new StringBuilder(req.url());
    char sep = req.url().contains("?") ? '&' : '?';
    for (var e : req.query().entrySet()) {
      for (String v : e.getValue()) {
        s.append(sep).append(enc(e.getKey())).append('=').append(enc(v));
        sep = '&';
      }
    }
    try {
      URI u = URI.create(s.toString());
      if (testBase == null) {
        return u;
      }
      String rewritten =
          testBase.replaceAll("/+$", "")
              + u.getRawPath()
              + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
      return URI.create(rewritten);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Invalid address " + req.url() + ": " + Why.of(e), e);
    }
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
  }

  /** Google asks us to slow down: 429, or a 403 for a rate limit or quota. */
  static boolean throttled(GoogleException e) {
    if (e.code() == 429) {
      return true;
    }
    if (e.code() != 403 || e.reason() == null) {
      return false;
    }
    String r = e.reason().toLowerCase(java.util.Locale.ROOT);
    return RATE_REASONS.contains(e.reason())
        || r.contains("ratelimit")
        || r.contains("limitexceeded")
        || r.contains("quota");
  }

  private static boolean retryable(Req req, GoogleException e) {
    if (e.code() == 429) {
      return true;
    }
    if (e.code() == 403 && e.reason() != null && RATE_REASONS.contains(e.reason())) {
      return true;
    }
    // A server error on a POST or PATCH might have been carried out: do not repeat it.
    return repeatable(req)
        && (e.code() == 500 || e.code() == 502 || e.code() == 503 || e.code() == 504);
  }

  private static long waitMillis(Raw response, int attempt) {
    Duration asked = retryAfter(response);
    if (asked != null) {
      return Math.min(60_000, asked.toMillis());
    }
    return Math.min(30_000, 1000L << Math.min(attempt, 10));
  }

  /** How long Google asked us to wait, at most a day; null if it did not say it in seconds. */
  private static Duration retryAfter(Raw response) {
    String s = response.header("retry-after");
    if (s == null || !s.strip().matches("\\d{1,9}")) {
      return null;
    }
    return Duration.ofSeconds(Math.min(86_400, Long.parseLong(s.strip())));
  }

  static GoogleException parseError(int status, byte[] body) {
    String text = new String(body, StandardCharsets.UTF_8);
    try {
      JsonNode root = JSON.readTree(text);
      JsonNode e = root.get("error");
      if (e != null && e.isObject()) {
        int code = e.path("code").asInt(status);
        String st = e.path("status").asString(null);
        String message = e.path("message").asString(null);
        String reason = null;
        JsonNode errs = e.get("errors");
        if (errs != null && errs.isArray() && !errs.isEmpty()) {
          reason = errs.get(0).path("reason").asString(null);
        }
        if (reason == null) {
          JsonNode details = e.get("details");
          if (details != null && details.isArray()) {
            for (JsonNode d : details) {
              if (d.hasNonNull("reason")) {
                reason = d.get("reason").asString();
                break;
              }
            }
          }
        }
        return new GoogleException(code, st, reason, message);
      }
      if (e != null && e.isString()) {
        // The OAuth style: {"error": "invalid_grant", "error_description": "..."}
        return new GoogleException(
            status, e.asString(), e.asString(), root.path("error_description").asString(null));
      }
    } catch (RuntimeException ignored) {
      // not JSON
    }
    return new GoogleException(status, null, null, snippet(text));
  }

  static String snippet(String text) {
    String t = text == null ? "" : text.strip();
    return t.length() > 200 ? t.substring(0, 200) + "..." : t;
  }

  /** The decoded list of header values for a name: used by tests and helpers. */
  static List<String> values(Map<String, List<String>> headers, String name) {
    for (var e : headers.entrySet()) {
      if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
        return e.getValue();
      }
    }
    return List.of();
  }
}
