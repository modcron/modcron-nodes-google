// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A local stand-in for Google's APIs. The tests never call the real Google. */
class FakeGoogle implements AutoCloseable {
  static final JsonMapper J = JsonMapper.builder().build();

  /** One request the fake saw. */
  record Seen(
      String method,
      String path,
      Map<String, List<String>> query,
      Map<String, String> headers,
      byte[] body,
      String rawPath) {
    String q(String name) {
      List<String> v = query.get(name);
      return v == null || v.isEmpty() ? null : v.getFirst();
    }

    String text() {
      return new String(body, StandardCharsets.UTF_8);
    }

    JsonNode json() {
      return J.readTree(body);
    }
  }

  /** What the fake answers. */
  record Answer(int status, String body, Map<String, String> headers) {
    /** Not a status: the connection is closed without an answer. */
    static final int DROPPED = -1;

    static Answer ok(String json) {
      return new Answer(200, json, Map.of());
    }

    static Answer status(int status, String json) {
      return new Answer(status, json, Map.of());
    }

    static Answer error(int code, String status, String message) {
      return new Answer(
          code,
          "{\"error\":{\"code\":"
              + code
              + ",\"message\":"
              + J.valueToTree(message)
              + ",\"status\":\""
              + status
              + "\"}}",
          Map.of());
    }

    static Answer rate(int code, String reason) {
      return new Answer(
          code,
          "{\"error\":{\"code\":"
              + code
              + ",\"message\":\"Rate limit\",\"errors\":[{\"reason\":\""
              + reason
              + "\"}],\"status\":\"RESOURCE_EXHAUSTED\"}}",
          Map.of());
    }
  }

  interface Handler {
    Answer handle(Seen s) throws Exception;
  }

  private record Route(String method, Pattern path, Handler handler) {}

  final HttpServer server;
  final List<Seen> seen = new CopyOnWriteArrayList<>();
  final List<Long> sleeps = new CopyOnWriteArrayList<>();

  /**
   * The account the fake is signed in as: what the triggers' account reads answer when no route
   * takes them (Calendar's {@code calendars/primary} id, Drive's {@code about} permissionId;
   * Gmail's profile is {@link FakeGmail}'s). Those fallback answers go to {@link #accountLookups},
   * not {@link #seen}, so tests of other calls need not count them.
   */
  volatile String account = "me@example.com";

  /** The token {@link #client} signs with; a new sign-in gives a new one. */
  volatile String token = "test-token";

  /** The server has no sign-in for the service: the polls of a trigger get no token. */
  volatile boolean signedOut;

  /** The server cannot renew the access token for now. */
  volatile boolean noToken;

  private String pollToken() throws com.modcron.node.NodeError {
    if (noToken) {
      throw new TokenUnavailable(new com.modcron.node.NodeError("The token address is down"));
    }
    if (signedOut) {
      throw new com.modcron.node.NeedsSigningIn("acc", Accounts.notSignedIn("acc"));
    }
    return token;
  }

  /** So many of the next calls, whatever they are, are refused with {@link #refuseWith}. */
  volatile int refuseNext;

  volatile int refuseWith = 403;

  /** Told of each call before it is answered. */
  volatile java.util.function.Consumer<Seen> before = s -> {};

  /** The calls refused so; they are not in {@link #seen}. */
  final List<Seen> refused = new CopyOnWriteArrayList<>();

  /** The account look-ups answered by the fake itself. */
  final List<Seen> accountLookups = new CopyOnWriteArrayList<>();

  /** The fake is now signed in as another account, with a new token. */
  void signInAs(String id, String newToken) {
    account = id;
    token = newToken;
  }

  private final List<Route> routes = new CopyOnWriteArrayList<>();

  FakeGoogle() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        ex -> {
          byte[] body = ex.getRequestBody().readAllBytes();
          Map<String, List<String>> query = new LinkedHashMap<>();
          String raw = ex.getRequestURI().getRawQuery();
          if (raw != null) {
            for (String pair : raw.split("&")) {
              int eq = pair.indexOf('=');
              String k =
                  URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
              String v =
                  eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
              query.computeIfAbsent(k, x -> new ArrayList<>()).add(v);
            }
          }
          Map<String, String> headers = new LinkedHashMap<>();
          ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), v.getFirst()));
          Seen s =
              new Seen(
                  ex.getRequestMethod(),
                  ex.getRequestURI().getPath(),
                  query,
                  headers,
                  body,
                  ex.getRequestURI().getRawPath());
          Answer a = null;
          before.accept(s);
          if (refuseNext > 0) {
            refuseNext--;
            refused.add(s);
            a = Answer.error(refuseWith, "REFUSED", "No");
          }
          for (int i = routes.size() - 1; a == null && i >= 0; i--) {
            Route r = routes.get(i);
            if (r.method().equals(s.method()) && r.path().matcher(s.path()).matches()) {
              seen.add(s);
              try {
                a = r.handler().handle(s);
              } catch (Exception e) {
                a = Answer.error(500, "INTERNAL", "fake failed: " + e);
              }
              break;
            }
          }
          String who = J.writeValueAsString(account);
          if (a == null
              && s.method().equals("GET")
              && s.path().equals("/calendar/v3/calendars/primary")) {
            accountLookups.add(s);
            a = Answer.ok("{\"id\":" + who + "}");
          } else if (a == null && s.method().equals("GET") && s.path().equals("/drive/v3/about")) {
            accountLookups.add(s);
            a = Answer.ok("{\"user\":{\"permissionId\":" + who + "}}");
          } else if (a == null) {
            seen.add(s);
            a = Answer.error(404, "NOT_FOUND", "No route for " + s.method() + " " + s.path());
          }
          if (a.status() == Answer.DROPPED) {
            ex.close();
            return;
          }
          byte[] out = a.body().getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().set("Content-Type", "application/json");
          a.headers().forEach((k, v) -> ex.getResponseHeaders().set(k, v));
          ex.sendResponseHeaders(a.status(), out.length == 0 ? -1 : out.length);
          if (out.length > 0) {
            ex.getResponseBody().write(out);
          }
          ex.close();
        });
    server.start();
  }

  /** Answers requests whose path matches the regex; later routes win over earlier ones. */
  FakeGoogle on(String method, String pathRegex, Handler h) {
    routes.add(new Route(method, Pattern.compile(pathRegex), h));
    return this;
  }

  FakeGoogle on(String method, String pathRegex, String json) {
    return on(method, pathRegex, s -> Answer.ok(json));
  }

  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  /** A client that talks to this fake, with a fixed token and no real waiting. */
  GoogleClient client() {
    return TestHttp.google(() -> token, base(), 3, sleeps::add);
  }

  /** A source of clients of this fake; a trigger's are signed with the token of its poll. */
  ClientSource source() {
    return new ClientSource() {
      @Override
      public GoogleClient client(com.modcron.node.NodeHost<?> host, String service) {
        return FakeGoogle.this.client();
      }

      @Override
      public TokenSource tokens(com.modcron.node.NodeHost<?> host, String service) {
        return FakeGoogle.this::pollToken;
      }

      @Override
      public GoogleClient client(
          com.modcron.node.NodeHost<?> host,
          String service,
          GoogleClient.Sleeper wait,
          TokenSource tokens) {
        return TestHttp.google(tokens, base(), 3, sleeps::add);
      }
    };
  }

  List<Seen> seen(String method, String pathRegex) {
    Pattern p = Pattern.compile(pathRegex);
    return seen.stream()
        .filter(s -> s.method().equals(method) && p.matcher(s.path()).matches())
        .toList();
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
