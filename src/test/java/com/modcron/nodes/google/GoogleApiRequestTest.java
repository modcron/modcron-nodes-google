// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GoogleApiRequestTest {
  static final JsonMapper J = JsonMapper.builder().build();
  FakeGoogle fake;
  GoogleApiRequest node;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    node = new GoogleApiRequest(fake.source());
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  static GoogleApiRequest.Config get(String url, Map<String, String> query) {
    return new GoogleApiRequest.Config(
        "acc", "GET", url, query, null, "none", null, null, null, null, false, null, null, null);
  }

  Message run(GoogleApiRequest.Config c, Message in) throws Exception {
    return node.onMessage(in, new TestHost<>(c)).emissions().getFirst().message();
  }

  Message run(GoogleApiRequest.Config c, String payload) throws Exception {
    return run(c, TestMessage.of(payload));
  }

  @Test
  void callsTheUrlWithTemplatedQuerySigned() throws Exception {
    fake.on("GET", "/drive/v3/files", "{\"files\":[{\"id\":\"1\"}]}");
    Message m =
        run(
            get(
                "https://www.googleapis.com/drive/v3/files",
                Map.of("q", "name = '{{payload.n}}'", "empty", "")),
            "{\"n\":\"x\"}");
    assertThat(m.payload().get("files")).hasSize(1);
    var seen = fake.seen.getFirst();
    assertThat(seen.q("q")).isEqualTo("name = 'x'");
    assertThat(seen.query()).doesNotContainKey("empty");
    assertThat(seen.headers().get("authorization")).isEqualTo("Bearer test-token");
  }

  @Test
  void onlyHttpsUnderGoogleapisCom() throws Exception {
    for (String bad :
        new String[] {
          "http://www.googleapis.com/x",
          "https://evil.com/x",
          "https://googleapis.com.evil.com/x",
          "https://user@www.googleapis.com/x",
          "https://notgoogleapis.com/x"
        }) {
      assertThatThrownBy(() -> run(get(bad, null), "{}"))
          .isInstanceOf(NodeError.class)
          .hasMessageContaining("under googleapis.com");
    }
    assertThat(fake.seen).isEmpty();
    assertThat(GoogleApiRequest.checkUrl("https://googleapis.com/x")).isNotNull();
    assertThat(node.validate(get("http://x.com", null), null))
        .extracting(com.modcron.node.Problem::field)
        .contains("url");
    assertThat(node.validate(get("https://sheets.googleapis.com/v4/x", null), null)).isEmpty();
  }

  @Test
  void theAuthorizationHeaderCannotBeOverridden() {
    var c =
        new GoogleApiRequest.Config(
            "acc",
            "GET",
            "https://www.googleapis.com/x",
            null,
            Map.of("authorization", "Bearer evil"),
            "none",
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            null);
    assertThatThrownBy(() -> run(c, "{}")).hasMessageContaining("set by the service");
  }

  @Test
  void sendsAJsonBodyWithTemplatesOrFromAPath() throws Exception {
    fake.on("POST", "/tasks/v1/lists", "{\"id\":\"l1\"}");
    var c =
        new GoogleApiRequest.Config(
            "acc",
            "POST",
            "https://tasks.googleapis.com/tasks/v1/lists",
            null,
            Map.of("X-Test", "{{payload.t}}"),
            "json",
            J.readTree("{\"title\":\"List {{payload.t}}\",\"n\":3,\"tags\":[\"{{payload.t}}\"]}"),
            null,
            null,
            null,
            false,
            null,
            null,
            "payload.result");
    Message m = run(c, "{\"t\":\"A\"}");
    assertThat(m.payload().get("result").get("id").asString()).isEqualTo("l1");
    assertThat(m.payload().get("t").asString()).isEqualTo("A");
    var seen = fake.seen.getFirst();
    assertThat(seen.json().toString()).isEqualTo("{\"title\":\"List A\",\"n\":3,\"tags\":[\"A\"]}");
    assertThat(seen.headers().get("x-test")).isEqualTo("A");

    var p =
        new GoogleApiRequest.Config(
            "acc",
            "POST",
            "https://tasks.googleapis.com/tasks/v1/lists",
            null,
            null,
            "json",
            null,
            "payload.doc",
            null,
            null,
            false,
            null,
            null,
            null);
    run(p, "{\"doc\":{\"title\":\"direct\"}}");
    assertThat(fake.seen.getLast().json().toString()).isEqualTo("{\"title\":\"direct\"}");
    assertThatThrownBy(() -> run(p, "{}")).hasMessageContaining("no value at payload.doc");
  }

  @Test
  void sendsAnAttachmentAsTheBody() throws Exception {
    fake.on("POST", "/upload/drive/v3/files", "{\"id\":\"f1\"}");
    var c =
        new GoogleApiRequest.Config(
            "acc",
            "POST",
            "https://www.googleapis.com/upload/drive/v3/files",
            Map.of("uploadType", "media"),
            null,
            "attachment",
            null,
            null,
            "doc.txt",
            null,
            false,
            null,
            null,
            null);
    var in =
        TestMessage.of("{}")
            .withAttachment("doc.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8));
    run(c, in);
    var seen = fake.seen.getFirst();
    assertThat(seen.text()).isEqualTo("hello");
    assertThat(seen.headers().get("content-type")).isEqualTo("text/plain");
    assertThatThrownBy(() ->
            run(
                new GoogleApiRequest.Config(
                    "acc",
                    "POST",
                    "https://www.googleapis.com/upload/drive/v3/files",
                    null,
                    null,
                    "attachment",
                    null,
                    null,
                    "nope",
                    null,
                    false,
                    null,
                    null,
                    null),
                in))
        .hasMessage("The message has no attachment named 'nope'");
  }

  @Test
  void aNonJsonAnswerBecomesAnAttachment() throws Exception {
    fake.on(
        "GET",
        "/drive/v3/files/f1",
        s -> new FakeGoogle.Answer(200, "raw,csv\n1,2", Map.of("Content-Type", "text/csv")));
    Message m = run(get("https://www.googleapis.com/drive/v3/files/f1?alt=media", null), "{}");
    assertThat(m.payload().get("contentType").asString()).startsWith("text/csv");
    assertThat(new String(m.attachments().get("response").copyBytes(), StandardCharsets.UTF_8))
        .isEqualTo("raw,csv\n1,2");
  }

  @Test
  void followsPagingAndJoinsTheList() throws Exception {
    fake.on(
        "GET",
        "/drive/v3/files",
        s ->
            switch (s.q("pageToken") == null ? "" : s.q("pageToken")) {
              case "" ->
                  FakeGoogle.Answer.ok("{\"kind\":\"k\",\"files\":[1,2],\"nextPageToken\":\"a\"}");
              case "a" -> FakeGoogle.Answer.ok("{\"files\":[3],\"nextPageToken\":\"b\"}");
              default -> FakeGoogle.Answer.ok("{\"files\":[4]}");
            });
    var c =
        new GoogleApiRequest.Config(
            "acc",
            "GET",
            "https://www.googleapis.com/drive/v3/files",
            null,
            null,
            "none",
            null,
            null,
            null,
            null,
            true,
            null,
            null,
            null);
    JsonNode r = run(c, "{}").payload();
    assertThat(r.get("files").toString()).isEqualTo("[1,2,3,4]");
    assertThat(r.get("pages").asInt()).isEqualTo(3);
    assertThat(r.has("nextPageToken")).isFalse();
    assertThat(r.get("kind").asString()).isEqualTo("k");

    var two =
        new GoogleApiRequest.Config(
            "acc",
            "GET",
            "https://www.googleapis.com/drive/v3/files",
            null,
            null,
            "none",
            null,
            null,
            null,
            null,
            true,
            "files",
            2,
            null);
    assertThat(run(two, "{}").payload().get("files").toString()).isEqualTo("[1,2,3]");
  }

  @Test
  void errorsKeepGoogleCodeStatusAndMessage() {
    fake.on(
        "GET",
        "/drive/v3/files/x",
        s -> FakeGoogle.Answer.error(403, "PERMISSION_DENIED", "No access"));
    assertThatThrownBy(() -> run(get("https://www.googleapis.com/drive/v3/files/x", null), "{}"))
        .hasMessage("Google error 403 PERMISSION_DENIED: No access");
  }

  @Test
  void throttlingIsRetriedForAnyMethod() throws Exception {
    int[] n = {0};
    fake.on(
        "POST",
        "/x/y",
        s ->
            n[0]++ == 0
                ? FakeGoogle.Answer.rate(429, "rateLimitExceeded")
                : FakeGoogle.Answer.ok("{\"ok\":true}"));
    var c =
        new GoogleApiRequest.Config(
            "acc",
            "POST",
            "https://www.googleapis.com/x/y",
            null,
            null,
            "json",
            J.readTree("{}"),
            null,
            null,
            null,
            false,
            null,
            null,
            null);
    assertThat(run(c, "{}").payload().get("ok").asBoolean()).isTrue();
    assertThat(fake.sleeps).containsExactly(1000L);
  }

  @Test
  void aGetOrDeleteSendsNoBodyEvenIfOneIsSaved() throws Exception {
    fake.on("GET", "/x/z", "{}");
    var c =
        new GoogleApiRequest.Config(
            "acc",
            "GET",
            "https://www.googleapis.com/x/z",
            null,
            null,
            "json",
            J.readTree("{\"a\":1}"),
            null,
            null,
            null,
            false,
            null,
            null,
            null);
    run(c, "{}");
    assertThat(fake.seen.getFirst().body()).isEmpty();
  }

  // ------------------------------------------------ templates in the address

  static String pj(String key, String value) {
    return J.createObjectNode().put(key, value).toString();
  }

  @Test
  void anIdInTheAddressIsEncodedAsOnePiece() throws Exception {
    fake.on("GET", "/gmail/v1/users/me/messages/.*", "{\"id\":\"x\"}");
    run(
        get("https://gmail.googleapis.com/gmail/v1/users/me/messages/{{payload.id}}", null),
        pj("id", "AA/b+c=d e"));
    assertThat(fake.seen.getLast().rawPath())
        .isEqualTo("/gmail/v1/users/me/messages/AA%2Fb%2Bc%3Dd%20e");
  }

  @Test
  void aPathFromTheMessageNeedsTripleBracesAndAWholeAddressIsTakenAsItIs() throws Exception {
    fake.on("GET", "/drive/v3/files", "{\"files\":[]}");
    String in = "{\"path\":\"/drive/v3/files\",\"q\":\"a&b\"}";
    run(get("https://www.googleapis.com{{{payload.path}}}?x={{payload.q}}", null), in);
    assertThat(fake.seen.getLast().rawPath()).isEqualTo("/drive/v3/files");
    assertThat(fake.seen.getLast().q("x")).isEqualTo("a&b");
    // With {{ }} the / are encoded: one segment, which Google does not know.
    fake.on("GET", "//drive/v3/files", "{}");
    run(get("https://www.googleapis.com/{{payload.path}}", null), in);
    assertThat(fake.seen.getLast().rawPath()).isEqualTo("/%2Fdrive%2Fv3%2Ffiles");
    // A whole address as the only placeholder, with either form.
    String whole = pj("url", "https://www.googleapis.com/drive/v3/files");
    run(get("{{payload.url}}", null), whole);
    run(get("{{{payload.url}}}", null), whole);
    assertThat(fake.seen.getLast().rawPath()).isEqualTo("/drive/v3/files");
  }

  @Test
  void theAddressCheckRefusesEveryWayOut() throws Exception {
    for (String v :
        new String[] {"@evil.example/x", "//evil.example/x", ".evil.example/x", ":8443/x"}) {
      assertThatThrownBy(
              () -> run(get("https://www.googleapis.com{{{payload.p}}}", null), pj("p", v)))
          .as(v)
          .isInstanceOf(NodeError.class);
    }
    for (String v :
        new String[] {
          "@evil.example/x",
          "//evil.example/x",
          ".evil.example/x",
          "https://evil.example/x",
          "https://www.googleapis.com/drive/../../x",
          "https://www.googleapis.com/drive/%2e%2e/x",
          "https://www.googleapis.com/drive/%2E/x",
          "http://www.googleapis.com/x"
        }) {
      assertThatThrownBy(() -> run(get("{{{payload.p}}}", null), pj("p", v)))
          .as("whole: " + v)
          .isInstanceOf(NodeError.class);
    }
    assertThatThrownBy(
            () -> run(get("https://{{payload.h}}/x", null), pj("h", "www.googleapis.com")))
        .hasMessageContaining("{{{payload.h}}}");
    assertThat(fake.seen).isEmpty();
    // {{ }} encodes a value into one segment, but a proxy may decode %2F again: ..%2F is refused
    // too; an encoded / in an ordinary value still goes through.
    fake.on("GET", "/drive/.*", "{}");
    assertThatThrownBy(() ->
            run(get("https://www.googleapis.com/drive/{{payload.p}}", null), pj("p", "../../x")))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("'..' segment");
    assertThat(fake.seen).isEmpty();
    run(get("https://www.googleapis.com/drive/{{payload.p}}", null), pj("p", "Q1/Q2"));
    assertThat(fake.seen.getLast().rawPath()).isEqualTo("/drive/Q1%2FQ2");
  }

  @Test
  void theSharedCheckCoversDotSegmentsAndUserInfo() {
    for (String bad :
        new String[] {
          "https://www.googleapis.com/a/../b",
          "https://www.googleapis.com/a/%2e%2E/b",
          "https://www.googleapis.com/./b",
          "https://u:p@www.googleapis.com/b",
          "https://www.googleapis.com.evil.example/b",
          "https://www.googleapis.com:444/b",
          "//www.googleapis.com/b",
          "https://www.googleapis.com/a b"
        }) {
      assertThatThrownBy(() -> GoogleClient.checkAddress(bad))
          .as(bad)
          .isInstanceOf(NodeError.class);
    }
  }

  @Test
  void validateUsesTheUrlRules() {
    assertThat(
            node.validate(
                get("https://gmail.googleapis.com/gmail/v1/users/me/messages/{{payload.id}}", null),
                null))
        .isEmpty();
    assertThat(node.validate(get("{{payload.url}}", null), null)).isEmpty();
    assertThat(node.validate(get("https://www.googleapis.com{{{payload.path}}}", null), null))
        .isEmpty();
    assertThat(node.validate(get("https://{{payload.host}}/x", null), null))
        .singleElement()
        .satisfies(p -> assertThat(p.message()).contains("{{{payload.host}}}"));
    assertThat(node.validate(get("https://www.googleapis.com/{{payload.x", null), null)).hasSize(1);
    assertThat(node.validate(get("https://www.googleapis.com/a/../b", null), null)).hasSize(1);
  }
}
