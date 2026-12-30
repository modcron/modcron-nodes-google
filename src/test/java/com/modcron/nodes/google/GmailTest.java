// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GmailTest {
  static final JsonMapper J = JsonMapper.builder().build();
  FakeGoogle fake;
  FakeGmail mail;
  Gmail node;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    mail = new FakeGmail(fake);
    node = new Gmail(fake.source());
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  Gmail.Config config(String op) {
    return new Gmail.Config(
        "acc",
        op,
        null,
        null,
        50,
        false,
        false,
        "{{payload.id}}",
        false,
        null,
        null,
        null,
        null,
        null,
        null,
        "text",
        null,
        false,
        null,
        null,
        null,
        null);
  }

  Gmail.Config with(
      String op,
      String query,
      Integer limit,
      Boolean fetchEach,
      String to,
      String subject,
      String body,
      String attach) {
    return new Gmail.Config(
        "acc",
        op,
        query,
        null,
        limit,
        fetchEach,
        false,
        "{{payload.id}}",
        false,
        null,
        to,
        null,
        null,
        subject,
        body,
        "text",
        attach,
        false,
        null,
        null,
        null,
        null);
  }

  Message run(Gmail.Config c, String payload) throws Exception {
    var host = new TestHost<>(c);
    var out = node.onMessage(TestMessage.of(payload), host);
    assertThat(out.emissions()).hasSize(1);
    return out.emissions().getFirst().message();
  }

  static String decode(String raw) {
    return new String(Base64.getUrlDecoder().decode(raw), StandardCharsets.UTF_8);
  }

  @Test
  void listFollowsPagesAndSearches() throws Exception {
    mail.add("a@x.com", "Invoice 1", "one", "INBOX");
    mail.add("b@x.com", "Hello", "two", "INBOX");
    mail.add("a@x.com", "Invoice 2", "three", "INBOX");
    mail.add("a@x.com", "Invoice 3", "four", "INBOX");
    Message m = run(with("list", "from:a@x.com", 0, false, null, null, null, null), "{}");
    assertThat(m.payload().get("count").asInt()).isEqualTo(3);
    assertThat(m.payload().get("messages").get(0).get("id").asString()).isEqualTo("m4");
    assertThat(fake.seen("GET", FakeGmail.P + "/messages")).hasSize(2);

    Message limited = run(with("list", "from:a@x.com", 2, false, null, null, null, null), "{}");
    assertThat(limited.payload().get("count").asInt()).isEqualTo(2);
  }

  @Test
  void listCanFetchEachMessageParsed() throws Exception {
    mail.add("Ann <a@x.com>", "Hi", "body text", "INBOX");
    Message m = run(with("list", null, 10, true, null, null, null, null), "{}");
    JsonNode first = m.payload().get("messages").get(0);
    assertThat(first.get("subject").asString()).isEqualTo("Hi");
    assertThat(first.get("fromAddress").asString()).isEqualTo("a@x.com");
    assertThat(first.get("text").asString()).isEqualTo("body text");
    assertThat(first.get("html").asString()).isEqualTo("<p>body text</p>");
  }

  @Test
  void listByLabelNameResolvesTheId() throws Exception {
    mail.add("a@x.com", "Bill", "x", "Label_7");
    mail.add("a@x.com", "Other", "x", "INBOX");
    var c =
        new Gmail.Config(
            "acc",
            "list",
            null,
            "Invoices",
            10,
            false,
            false,
            null,
            false,
            null,
            null,
            null,
            null,
            null,
            null,
            "text",
            null,
            false,
            null,
            null,
            null,
            null);
    Message m = run(c, "{}");
    assertThat(m.payload().get("count").asInt()).isEqualTo(1);
    assertThat(fake.seen("GET", FakeGmail.P + "/messages").getFirst().q("labelIds"))
        .isEqualTo("Label_7");
  }

  @Test
  void getParsesHeadersAndBodiesFromAPathId() throws Exception {
    String id = mail.add("Ann <a@x.com>", "Hi", "body text", "INBOX");
    Message m = run(config("get"), "{\"id\":\"" + id + "\"}");
    JsonNode p = m.payload();
    assertThat(p.get("subject").asString()).isEqualTo("Hi");
    assertThat(p.get("headers").get("message-id").asString()).isEqualTo("<m1@example.com>");
    assertThat(p.get("receivedAt").asString()).startsWith("2023-11-14T");
    assertThat(fake.seen("GET", FakeGmail.P + "/messages/m1").getFirst().q("format"))
        .isEqualTo("full");
  }

  /** The list used to give the same name twice, so a flow could not tell which file was which. */
  @Test
  void aRenamedAttachmentIsListedUnderItsNewNameWithItsOriginalName() throws Exception {
    String id = mail.add("a@x.com", "Files", "see", "INBOX");
    mail.attach(id, "image.png", "image/png", new byte[] {1});
    mail.attach(id, "image.png", "image/png", new byte[] {2});
    Message m = run(config("attachments"), "{\"id\":\"" + id + "\"}");
    assertThat(m.attachments()).containsOnlyKeys("image.png", "image (2).png");
    var listed = m.payload().get("attachments");
    assertThat(listed.get(0).get("filename").asString()).isEqualTo("image.png");
    assertThat(listed.get(0).has("originalName")).isFalse();
    assertThat(listed.get(1).get("filename").asString()).isEqualTo("image (2).png");
    assertThat(listed.get(1).get("originalName").asString()).isEqualTo("image.png");
  }

  @Test
  void getDownloadsAttachmentsIntoTheMessage() throws Exception {
    String id = mail.add("a@x.com", "Files", "see", "INBOX");
    mail.attach(id, "a.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8));
    mail.attach(id, "b.bin", "application/octet-stream", new byte[] {1, 2, 3});
    var c = config("attachments");
    Message m = run(c, "{\"id\":\"" + id + "\"}");
    assertThat(m.attachments()).containsOnlyKeys("a.txt", "b.bin");
    assertThat(new String(m.attachments().get("a.txt").copyBytes(), StandardCharsets.UTF_8))
        .isEqualTo("hello");
    assertThat(m.payload().get("attachments")).hasSize(2);

    var only =
        new Gmail.Config(
            "acc",
            "attachments",
            null,
            null,
            50,
            false,
            false,
            "{{payload.id}}",
            false,
            "b.bin",
            null,
            null,
            null,
            null,
            null,
            "text",
            null,
            false,
            null,
            null,
            null,
            null);
    assertThat(run(only, "{\"id\":\"" + id + "\"}").attachments()).containsOnlyKeys("b.bin");
  }

  @Test
  void sendBuildsMimeWithAttachmentsFromTheMessage() throws Exception {
    fake.on(
        "POST",
        FakeGmail.P + "/messages/send",
        "{\"id\":\"s1\",\"threadId\":\"ts1\",\"labelIds\":[\"SENT\"]}");
    var c =
        with(
            "send",
            null,
            null,
            null,
            "Bob <b@y.com>",
            "Grüße {{payload.who}}",
            "Hi {{payload.who}}",
            "report.txt");
    var in =
        TestMessage.of("{\"who\":\"Bob\"}")
            .withAttachment("report.txt", "text/plain", "data".getBytes(StandardCharsets.UTF_8));
    var host = new TestHost<>(c);
    var out = node.onMessage(in, host).emissions().getFirst().message();
    assertThat(out.payload().get("id").asString()).isEqualTo("s1");
    String raw =
        decode(
            fake.seen("POST", FakeGmail.P + "/messages/send")
                .getFirst()
                .json()
                .get("raw")
                .asString());
    assertThat(raw).contains("To: Bob <b@y.com>");
    assertThat(raw).contains("Subject: =?UTF-8?B?");
    assertThat(raw).contains("Content-Type: multipart/mixed");
    assertThat(raw).contains("filename=\"report.txt\"");
    assertThat(raw)
        .contains(Base64.getEncoder().encodeToString("Hi Bob".getBytes(StandardCharsets.UTF_8)));
    assertThat(raw)
        .contains(Base64.getEncoder().encodeToString("data".getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void aHeaderCannotCarryAnInjectedLine() throws Exception {
    fake.on("POST", FakeGmail.P + "/messages/send", "{\"id\":\"s1\"}");
    run(with("send", null, null, null, "b@y.com", "Hi\r\nBcc: evil@z.com", "x", null), "{}");
    String raw =
        decode(
            fake.seen("POST", FakeGmail.P + "/messages/send")
                .getFirst()
                .json()
                .get("raw")
                .asString());
    assertThat(raw).doesNotContain("\r\nBcc:");
  }

  @Test
  void aSendRefusedWith403IsSentOnce() {
    fake.on(
        "POST",
        FakeGmail.P + "/messages/send",
        s -> FakeGoogle.Answer.error(403, "PERMISSION_DENIED", "Insufficient Permission"));
    assertThatThrownBy(() -> run(with("send", null, null, null, "b@y.com", "s", "b", null), "{}"))
        .hasMessageContaining("403");
    assertThat(fake.seen("POST", FakeGmail.P + "/messages/send")).hasSize(1);
  }

  @Test
  void sendNeedsARecipientAndKnownAttachments() {
    assertThatThrownBy(() -> run(with("send", null, null, null, "", "s", "b", null), "{}"))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("nobody");
    assertThatThrownBy(
            () -> run(with("send", null, null, null, "a@b.com", "s", "b", "nope.txt"), "{}"))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("no attachment named 'nope.txt'");
    assertThat(fake.seen("POST", ".*")).isEmpty();
  }

  @Test
  void draftSavesWithoutSending() throws Exception {
    fake.on("POST", FakeGmail.P + "/drafts", "{\"id\":\"d1\",\"message\":{\"id\":\"m9\"}}");
    Message m = run(with("draft", null, null, null, "b@y.com", "s", "b", null), "{}");
    assertThat(m.payload().get("id").asString()).isEqualTo("d1");
    assertThat(
            fake.seen("POST", FakeGmail.P + "/drafts").getFirst().json().get("message").has("raw"))
        .isTrue();
  }

  @Test
  void replyKeepsTheThreadAndAnswersTheSender() throws Exception {
    String id = mail.add("Ann <ann@x.com>", "Question", "?", "INBOX");
    fake.on("POST", FakeGmail.P + "/messages/send", "{\"id\":\"r1\",\"threadId\":\"t" + id + "\"}");
    var c =
        new Gmail.Config(
            "acc",
            "reply",
            null,
            null,
            50,
            false,
            false,
            "{{payload.id}}",
            false,
            null,
            null,
            null,
            null,
            null,
            "Yes",
            "text",
            null,
            false,
            null,
            null,
            null,
            null);
    run(c, "{\"id\":\"" + id + "\"}");
    JsonNode sent = fake.seen("POST", FakeGmail.P + "/messages/send").getFirst().json();
    assertThat(sent.get("threadId").asString()).isEqualTo("t" + id);
    String raw = decode(sent.get("raw").asString());
    assertThat(raw).contains("To: Ann <ann@x.com>");
    assertThat(raw).contains("Subject: Re: Question");
    assertThat(raw).contains("In-Reply-To: <m1@example.com>");
    assertThat(raw).contains("References: <m1@example.com>");
  }

  @Test
  void replyAllAddsTheOthersButNotMe() throws Exception {
    String id = mail.add("Ann <ann@x.com>", "Q", "?", "INBOX");
    mail.messages
        .get(id)
        .get("payload")
        .get("headers")
        .forEach(h -> {
          if (h.get("name").asString().equals("To")) {
            ((tools.jackson.databind.node.ObjectNode) h)
                .put("value", "me@example.com, Cy <cy@x.com>");
          }
        });
    fake.on("POST", FakeGmail.P + "/messages/send", "{\"id\":\"r1\"}");
    var c =
        new Gmail.Config(
            "acc",
            "reply",
            null,
            null,
            50,
            false,
            false,
            "{{payload.id}}",
            false,
            null,
            null,
            null,
            null,
            null,
            "ok",
            "text",
            null,
            true,
            null,
            null,
            null,
            null);
    run(c, "{\"id\":\"" + id + "\"}");
    String raw =
        decode(
            fake.seen("POST", FakeGmail.P + "/messages/send")
                .getFirst()
                .json()
                .get("raw")
                .asString());
    assertThat(raw).contains("Cc: Cy <cy@x.com>").doesNotContain("me@example.com");
  }

  @Test
  void modifyResolvesLabelNamesAndKeepsSystemOnes() throws Exception {
    fake.on(
        "POST", FakeGmail.P + "/messages/m1/modify", "{\"id\":\"m1\",\"labelIds\":[\"Label_7\"]}");
    var c =
        new Gmail.Config(
            "acc",
            "modify",
            null,
            null,
            50,
            false,
            false,
            "m1",
            false,
            null,
            null,
            null,
            null,
            null,
            null,
            "text",
            null,
            false,
            "invoices, STARRED",
            "INBOX,UNREAD",
            null,
            null);
    run(c, "{}");
    JsonNode body = fake.seen("POST", FakeGmail.P + "/messages/m1/modify").getFirst().json();
    assertThat(body.get("addLabelIds").toString()).isEqualTo("[\"Label_7\",\"STARRED\"]");
    assertThat(body.get("removeLabelIds").toString()).isEqualTo("[\"INBOX\",\"UNREAD\"]");
  }

  @Test
  void modifyWithUnknownLabelIsAnError() {
    var c =
        new Gmail.Config(
            "acc", "modify", null, null, 50, false, false, "m1", false, null, null, null, null,
            null, null, "text", null, false, "Nope", null, null, null);
    assertThatThrownBy(() -> run(c, "{}")).hasMessage("There is no label 'Nope'");
  }

  @Test
  void deleteAndLabels() throws Exception {
    fake.on(
        "DELETE",
        FakeGmail.P + "/messages/m5",
        s -> new FakeGoogle.Answer(204, "", java.util.Map.of()));
    Message d =
        run(
            new Gmail.Config(
                "acc", "delete", null, null, 50, false, false, "m5", false, null, null, null, null,
                null, null, "text", null, false, null, null, null, null),
            "{}");
    assertThat(d.payload().get("deleted").asBoolean()).isTrue();

    Message l = run(config("labels-list"), "{}");
    assertThat(l.payload().get("labels")).hasSize(2);

    fake.on("POST", FakeGmail.P + "/labels", "{\"id\":\"Label_9\",\"name\":\"Clients\"}");
    Message created =
        run(
            new Gmail.Config(
                "acc",
                "labels-create",
                null,
                null,
                50,
                false,
                false,
                null,
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                "text",
                null,
                false,
                null,
                null,
                "Clients",
                null),
            "{}");
    assertThat(created.payload().get("id").asString()).isEqualTo("Label_9");
    assertThat(fake.seen("POST", FakeGmail.P + "/labels").getFirst().json().get("name").asString())
        .isEqualTo("Clients");
  }

  @Test
  void googleErrorsGoToTheErrorOutputWithCodeStatusAndMessage() {
    assertThatThrownBy(() -> run(config("get"), "{\"id\":\"nope\"}"))
        .isInstanceOf(GoogleException.class)
        .hasMessage("Google error 404 NOT_FOUND: Requested entity was not found.");
  }

  @Test
  void throttlingIsRetried() throws Exception {
    int[] n = {0};
    fake.on(
        "GET",
        FakeGmail.P + "/labels",
        s ->
            n[0]++ < 2
                ? FakeGoogle.Answer.rate(429, "rateLimitExceeded")
                : FakeGoogle.Answer.ok("{\"labels\":[]}"));
    run(config("labels-list"), "{}");
    assertThat(fake.sleeps).containsExactly(1000L, 2000L);
  }

  @Test
  void resultPathKeepsTheRestOfThePayload() throws Exception {
    mail.add("a@x.com", "S", "t", "INBOX");
    var c =
        new Gmail.Config(
            "acc",
            "list",
            null,
            null,
            5,
            false,
            false,
            null,
            false,
            null,
            null,
            null,
            null,
            null,
            null,
            "text",
            null,
            false,
            null,
            null,
            null,
            "payload.found");
    Message m = run(c, "{\"keep\":1}");
    assertThat(m.payload().get("keep").asInt()).isEqualTo(1);
    assertThat(m.payload().get("found").get("count").asInt()).isEqualTo(1);
  }

  @Test
  void runsInTheEngineAsANodeType() throws Exception {
    var r =
        com.modcron.engine.NodeTester.run(
            Gmail.class, "{\"service\":\"acc\",\"operation\":\"get\"}", "{}");
    // No server service is available in a plain engine: the node reports it on the error output.
    assertThat(r.error()).isNotNull();
  }

  @Test
  void withoutAServiceTheNodeSaysSoOnTheErrorOutput() {
    var c = config("labels-list");
    var blank =
        new Gmail.Config(
            null,
            "labels-list",
            null,
            null,
            50,
            false,
            false,
            null,
            false,
            null,
            null,
            null,
            null,
            null,
            null,
            "text",
            null,
            false,
            null,
            null,
            null,
            null);
    assertThatThrownBy(() -> new Gmail().onMessage(TestMessage.of("{}"), new TestHost<>(blank)))
        .isInstanceOf(NodeError.class)
        .hasMessageStartingWith("No service is chosen");
  }
}
