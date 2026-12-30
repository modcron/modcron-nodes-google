// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class GoogleClientTest {
  FakeGoogle fake;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  @Test
  void signsWithTheTokenAndKeepsQuery() throws Exception {
    fake.on("GET", "/x", "{\"ok\":true}");
    JsonNode r = fake.client().json(Req.get("https://www.googleapis.com/x").param("a b", "c&d"));
    assertThat(r.get("ok").asBoolean()).isTrue();
    assertThat(fake.seen.getFirst().headers().get("authorization")).isEqualTo("Bearer test-token");
    assertThat(fake.seen.getFirst().q("a b")).isEqualTo("c&d");
  }

  @Test
  void followsPages() throws Exception {
    fake.on(
        "GET",
        "/list",
        s ->
            s.q("pageToken") == null
                ? FakeGoogle.Answer.ok("{\"items\":[1,2],\"nextPageToken\":\"p2\"}")
                : s.q("pageToken").equals("p2")
                    ? FakeGoogle.Answer.ok("{\"items\":[3],\"nextPageToken\":\"p3\"}")
                    : FakeGoogle.Answer.ok("{\"items\":[4]}"));
    assertThat(fake.client().pages(Req.get("https://x.googleapis.com/list"), "items", 0).toString())
        .isEqualTo("[1,2,3,4]");
    assertThat(fake.client().pages(Req.get("https://x.googleapis.com/list"), "items", 3).toString())
        .isEqualTo("[1,2,3]");
  }

  @Test
  void throttlingIsRetriedWithBackOffAndRetryAfter() throws Exception {
    AtomicInteger n = new AtomicInteger();
    fake.on(
        "GET",
        "/t",
        s -> {
          int i = n.getAndIncrement();
          if (i == 0) {
            return new FakeGoogle.Answer(
                429,
                "{\"error\":{\"code\":429,\"status\":\"RESOURCE_EXHAUSTED\",\"message\":\"slow\"}}",
                java.util.Map.of("Retry-After", "7"));
          }
          if (i == 1) {
            return FakeGoogle.Answer.rate(403, "rateLimitExceeded");
          }
          return FakeGoogle.Answer.ok("{\"done\":1}");
        });
    assertThat(fake.client().json(Req.get("https://x.googleapis.com/t")).get("done").asInt())
        .isEqualTo(1);
    assertThat(fake.sleeps).containsExactly(7000L, 2000L);
  }

  @Test
  void givesUpAfterTheRetriesWithGooglesCodeStatusAndMessage() {
    fake.on("GET", "/t", s -> FakeGoogle.Answer.rate(429, "rateLimitExceeded"));
    assertThatThrownBy(() -> fake.client().json(Req.get("https://x.googleapis.com/t")))
        .isInstanceOfSatisfying(
            GoogleException.class,
            e -> {
              assertThat(e.code()).isEqualTo(429);
              assertThat(e.status()).isEqualTo("RESOURCE_EXHAUSTED");
              assertThat(e.getMessage())
                  .isEqualTo("Google error 429 RESOURCE_EXHAUSTED: Rate limit");
            });
    assertThat(fake.seen).hasSize(4);
  }

  @Test
  void otherErrorsAreNotRetried() {
    fake.on("GET", "/e", s -> FakeGoogle.Answer.error(404, "NOT_FOUND", "Not Found"));
    assertThatThrownBy(() -> fake.client().json(Req.get("https://x.googleapis.com/e")))
        .hasMessage("Google error 404 NOT_FOUND: Not Found");
    assertThat(fake.seen).hasSize(1);
    fake.on("GET", "/d", s -> FakeGoogle.Answer.rate(403, "dailyLimitExceeded"));
    assertThatThrownBy(() -> fake.client().json(Req.get("https://x.googleapis.com/d")))
        .isInstanceOf(GoogleException.class);
    assertThat(fake.sleeps).isEmpty();
  }

  @Test
  void aServerErrorOnACreatingCallIsNotRepeated() {
    fake.on("POST", "/c", s -> FakeGoogle.Answer.error(503, "UNAVAILABLE", "later"));
    fake.on("GET", "/g", s -> FakeGoogle.Answer.error(503, "UNAVAILABLE", "later"));
    assertThatThrownBy(() -> fake.client().send(Req.of("POST", "https://x.googleapis.com/c")))
        .isInstanceOf(GoogleException.class);
    assertThat(fake.seen).hasSize(1);
    assertThatThrownBy(() -> fake.client().send(Req.get("https://x.googleapis.com/g")))
        .isInstanceOf(GoogleException.class);
    assertThat(fake.seen).hasSize(5);
  }

  @Test
  void aServerErrorOnAPatchIsNotRepeatedAndSaysItMayHaveBeenCarriedOut() {
    fake.on("PATCH", "/p", s -> FakeGoogle.Answer.error(503, "UNAVAILABLE", "later"));
    fake.on("POST", "/c", s -> FakeGoogle.Answer.error(500, "INTERNAL", "oops"));
    assertThatThrownBy(() -> fake.client().send(Req.of("PATCH", "https://x.googleapis.com/p")))
        .isInstanceOf(GoogleException.class)
        .hasMessage("Google error 503 UNAVAILABLE: later; it may or may not have been carried out")
        .satisfies(e -> assertThat(((GoogleException) e).code()).isEqualTo(503));
    assertThatThrownBy(() -> fake.client().send(Req.of("POST", "https://x.googleapis.com/c")))
        .hasMessageEndingWith("it may or may not have been carried out");
    assertThat(fake.seen).hasSize(2);
    assertThat(fake.sleeps).isEmpty();
  }

  @Test
  void aPostWhoseConnectionDropsAfterSendingIsNotRepeated() throws Exception {
    try (var server = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
      AtomicInteger accepted = new AtomicInteger();
      Thread.ofVirtual()
          .start(() -> {
            while (!server.isClosed()) {
              try (var socket = server.accept()) {
                accepted.incrementAndGet();
                socket.getInputStream().read(new byte[8192]); // the request arrives ...
              } catch (java.io.IOException e) {
                return;
              } // ... and the connection is closed with no answer
            }
          });
      var client =
          TestHttp.google(
              () -> "t", "http://127.0.0.1:" + server.getLocalPort(), 3, fake.sleeps::add);
      for (String method : List.of("POST", "PATCH")) {
        int before = accepted.get();
        assertThatThrownBy(() ->
                client.send(
                    Req.of(method, "https://x.googleapis.com/c")
                        .json(tools.jackson.databind.node.JsonNodeFactory.instance.objectNode())))
            .isInstanceOf(com.modcron.node.NodeError.class)
            .hasMessageContaining("it may or may not have been carried out");
        assertThat(accepted.get() - before).as(method).isEqualTo(1);
      }
      assertThat(fake.sleeps).isEmpty();
    }
  }

  @Test
  void aCallThatCannotConnectSaysNothingWasSent() throws Exception {
    int port;
    try (var s = new java.net.ServerSocket(0)) {
      port = s.getLocalPort();
    }
    var client = TestHttp.google(() -> "t", "http://127.0.0.1:" + port, 3, fake.sleeps::add);
    assertThatThrownBy(() -> client.send(Req.of("POST", "https://x.googleapis.com/c")))
        .hasMessageStartingWith("Could not connect to Google (nothing was sent)");
  }

  /**
   * A DELETE repeated after a 5xx whose first try went through gets a 404;
   * that is the delete done, not an error. A 404 on a first try stays an error.
   */
  @Test
  void a404OnARepeatedDeleteIsTheDeleteDone() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    fake.on(
        "DELETE",
        "/d",
        s ->
            calls.incrementAndGet() == 1
                ? FakeGoogle.Answer.error(503, "UNAVAILABLE", "later") // it went through anyway
                : FakeGoogle.Answer.error(404, "NOT_FOUND", "Not Found"));
    Reply r = fake.client().send(Req.of("DELETE", "https://x.googleapis.com/d"));
    assertThat(r.status()).isEqualTo(204);
    assertThat(calls).hasValue(2);
    fake.on("DELETE", "/gone", s -> FakeGoogle.Answer.error(404, "NOT_FOUND", "Not Found"));
    assertThatThrownBy(() -> fake.client().send(Req.of("DELETE", "https://x.googleapis.com/gone")))
        .isInstanceOf(GoogleException.class)
        .hasMessageContaining("404");
    fake.on(
        "DELETE",
        "/limited",
        s ->
            calls.incrementAndGet() == 3
                ? FakeGoogle.Answer.rate(429, "rateLimitExceeded") // refused: not carried out
                : FakeGoogle.Answer.error(404, "NOT_FOUND", "Not Found"));
    assertThatThrownBy(
            () -> fake.client().send(Req.of("DELETE", "https://x.googleapis.com/limited")))
        .isInstanceOf(GoogleException.class);
  }

  @Test
  void a401AsksForAFreshTokenOnce() throws Exception {
    AtomicInteger tokens = new AtomicInteger();
    AtomicInteger invalidated = new AtomicInteger();
    TokenSource ts =
        new TokenSource() {
          public String accessToken() {
            return "t" + tokens.incrementAndGet();
          }

          public void invalidate() {
            invalidated.incrementAndGet();
          }
        };
    fake.on(
        "GET",
        "/a",
        s ->
            s.headers().get("authorization").equals("Bearer t2")
                ? FakeGoogle.Answer.ok("{}")
                : FakeGoogle.Answer.error(401, "UNAUTHENTICATED", "expired"));
    TestHttp.google(ts, fake.base(), 3, ms -> {}).json(Req.get("https://x.googleapis.com/a"));
    assertThat(invalidated.get()).isEqualTo(1);
    assertThat(fake.seen).hasSize(2);
  }

  /** Tokens t1, t2, ...; counts invalidate; may say a 403 is worth a current token. */
  static final class CountingTokens implements TokenSource {
    final AtomicInteger asked = new AtomicInteger();
    final AtomicInteger invalidated = new AtomicInteger();
    final boolean renewsForAccessDenied;

    CountingTokens(boolean renewsForAccessDenied) {
      this.renewsForAccessDenied = renewsForAccessDenied;
    }

    @Override
    public String accessToken() {
      return "t" + asked.incrementAndGet();
    }

    @Override
    public void invalidate() {
      invalidated.incrementAndGet();
    }

    @Override
    public boolean mayRenewForAccessDenied() {
      return renewsForAccessDenied;
    }
  }

  @Test
  void a403IsNotSentAgainForANode() {
    for (String method : List.of("POST", "GET", "PATCH", "DELETE")) {
      fake.on(
          method,
          "/f" + method,
          s -> FakeGoogle.Answer.error(403, "PERMISSION_DENIED", "Insufficient Permission"));
      CountingTokens t = new CountingTokens(false);
      assertThatThrownBy(() ->
              TestHttp.google(t, fake.base(), 3, ms -> {})
                  .send(Req.of(method, "https://gmail.googleapis.com/f" + method)))
          .as(method)
          .isInstanceOfSatisfying(GoogleException.class, e -> assertThat(e.code()).isEqualTo(403));
      assertThat(fake.seen.stream().filter(s -> s.path().equals("/f" + method)))
          .as(method)
          .hasSize(1);
      assertThat(t.asked.get()).as(method).isEqualTo(1);
    }
  }

  @Test
  void aTokenSourceThatMayRenewForA403GetsOneMoreTry() throws Exception {
    // A trigger's round token: after a 403 the server's current token may be another account's.
    fake.on(
        "GET",
        "/r",
        s ->
            s.headers().get("authorization").equals("Bearer t2")
                ? FakeGoogle.Answer.ok("{}")
                : FakeGoogle.Answer.error(403, "PERMISSION_DENIED", "no"));
    CountingTokens t = new CountingTokens(true);
    TestHttp.google(t, fake.base(), 3, ms -> {}).json(Req.get("https://x.googleapis.com/r"));
    assertThat(t.invalidated.get()).isEqualTo(1);
    assertThat(fake.seen).hasSize(2);
  }

  @Test
  void a403ForARateLimitIsStillWaitedForAndSentAgain() throws Exception {
    AtomicInteger n = new AtomicInteger();
    fake.on(
        "POST",
        "/rl",
        s ->
            n.incrementAndGet() == 1
                ? FakeGoogle.Answer.rate(403, "userRateLimitExceeded")
                : FakeGoogle.Answer.ok("{}"));
    TestHttp.google(new CountingTokens(false), fake.base(), 3, ms -> {})
        .send(Req.of("POST", "https://gmail.googleapis.com/rl"));
    assertThat(n.get()).isEqualTo(2);
  }

  @Test
  void anErrorThatIsNotJsonStillGivesTheStatus() {
    fake.on("GET", "/h", s -> FakeGoogle.Answer.status(502, "<html>bad gateway</html>"));
    assertThatThrownBy(() -> fake.client().send(Req.get("https://x.googleapis.com/h")))
        .hasMessageContaining("502")
        .hasMessageContaining("bad gateway");
  }

  @Test
  void theTokenIsNeverSentToAnotherHost() {
    var real = TestHttp.google(() -> "secret-token", null, 5, ms -> {});
    for (String url :
        new String[] {
          "https://evil.example.com/x",
          "http://www.googleapis.com/x",
          "https://www.googleapis.com:8443/x",
          "https://googleapis.com.evil.com/x",
          "https://user@www.googleapis.com/x"
        }) {
      assertThatThrownBy(() -> real.send(Req.get(url)))
          .as(url)
          .hasMessageStartingWith("Refusing to send the sign-in token");
    }
    assertThat(fake.seen).isEmpty();
  }

  @Test
  void aRedirectToAnotherHostIsFollowedWithoutTheToken() throws Exception {
    try (var other = new FakeGoogle()) {
      other.on(
          "GET",
          "/file",
          s -> new FakeGoogle.Answer(200, "bytes", java.util.Map.of("Content-Type", "text/plain")));
      fake.on(
          "GET",
          "/start",
          s ->
              new FakeGoogle.Answer(302, "", java.util.Map.of("Location", other.base() + "/file")));
      Reply r = fake.client().send(Req.get("https://www.googleapis.com/start"));
      assertThat(r.text()).isEqualTo("bytes");
      assertThat(other.seen.getFirst().headers()).doesNotContainKey("authorization");
      assertThat(fake.seen.getFirst().headers().get("authorization"))
          .isEqualTo("Bearer test-token");
    }
  }

  @Test
  void aRedirectInsideTheSameOriginKeepsTheToken() throws Exception {
    fake.on("GET", "/a", s -> new FakeGoogle.Answer(307, "", java.util.Map.of("Location", "/b")));
    fake.on("GET", "/b", "{\"ok\":1}");
    fake.client().send(Req.get("https://www.googleapis.com/a"));
    assertThat(fake.seen.getLast().headers().get("authorization")).isEqualTo("Bearer test-token");
  }

  @Test
  void anAnswerOverTheLimitIsRefusedNotReadWhole() throws Exception {
    fake.on("GET", "/big", s -> FakeGoogle.Answer.ok("x".repeat(3 * 1024 * 1024)));
    assertThatThrownBy(() ->
            fake.client()
                .send(Req.get("https://www.googleapis.com/big").allowBytes(2 * 1024 * 1024)))
        .hasMessage("The answer is larger than 2 MB");
    assertThat(
            fake.client()
                .send(Req.get("https://www.googleapis.com/big").allowBytes(4 * 1024 * 1024))
                .body())
        .hasSize(3 * 1024 * 1024);
    fake.on("GET", "/e", s -> FakeGoogle.Answer.status(500, "y".repeat(11 * 1024 * 1024)));
    assertThatThrownBy(() -> fake.client().send(Req.get("https://www.googleapis.com/e")))
        .hasMessage("The answer is larger than 10 MB");
  }

  /** Dot segments hidden behind ;parameters or encoded slashes. */
  @Test
  void dotSegmentsBehindASemicolonOrEncodedSlashesAreRefused() throws Exception {
    for (String bad :
        List.of(
            "https://x.googleapis.com/a/..;/b",
            "https://x.googleapis.com/a/..%3b/b",
            "https://x.googleapis.com/a/%2e.%3Bx=1/b",
            "https://x.googleapis.com/a/..:/b",
            "https://x.googleapis.com/a/..%3A/b",
            "https://x.googleapis.com/a/.;x=1/b",
            "https://x.googleapis.com/a/%2e%2E;/b",
            "https://x.googleapis.com/a%2f..%2fb",
            "https://x.googleapis.com/a%2F..%2Fb",
            "https://x.googleapis.com/a%5c..%5cb",
            "https://x.googleapis.com/a/..%2fb")) {
      assertThatThrownBy(() -> GoogleClient.checkAddress(bad))
          .as(bad)
          .isInstanceOf(com.modcron.node.NodeError.class)
          .hasMessageContaining("segment");
    }
    // An encoded slash inside a name is fine (a Sheets tab named Q1/Q2), and so is ; in a name.
    GoogleClient.checkAddress("https://sheets.googleapis.com/v4/spreadsheets/S/values/Q1%2FQ2!A1");
    GoogleClient.checkAddress("https://x.googleapis.com/a/b;c/d");
  }
}
