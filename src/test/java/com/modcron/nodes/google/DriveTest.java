// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class DriveTest {
  FakeGoogle fake;
  Drive node;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    node = new Drive(fake.source());
  }

  @AfterEach
  void stop() {
    fake.close();
    Drive.resumableOver = 5 * 1024 * 1024;
  }

  /** Builds a config: only the named fields are set. */
  static class B {
    String op,
        query,
        inFolder,
        orderBy,
        fileId = "{{payload.id}}",
        exportAs,
        attachment,
        name,
        folder,
        contentType,
        shareType,
        shareWith,
        role,
        result;
    Boolean trashed = false, tell = false;
    Integer limit;

    B(String op) {
      this.op = op;
    }

    Drive.Config build() {
      return new Drive.Config(
          "acc",
          op,
          query,
          inFolder,
          trashed,
          orderBy,
          limit,
          fileId,
          exportAs,
          attachment,
          name,
          folder,
          contentType,
          shareType,
          shareWith,
          role,
          tell,
          result);
    }
  }

  Message run(B b, Message in) throws Exception {
    return node.onMessage(in, new TestHost<>(b.build())).emissions().getFirst().message();
  }

  Message run(B b, String payload) throws Exception {
    return run(b, TestMessage.of(payload));
  }

  @Test
  void listBuildsTheQueryAndFollowsPages() throws Exception {
    fake.on(
        "GET",
        "/drive/v3/files",
        s ->
            s.q("pageToken") == null
                ? FakeGoogle.Answer.ok(
                    "{\"files\":[{\"id\":\"1\"},{\"id\":\"2\"}],\"nextPageToken\":\"p\"}")
                : FakeGoogle.Answer.ok("{\"files\":[{\"id\":\"3\"}]}"));
    var b = new B("list");
    b.query = "name contains '{{payload.n}}'";
    b.inFolder = "fold'er";
    b.limit = 0;
    Message m = run(b, "{\"n\":\"inv\"}");
    assertThat(m.payload().get("count").asInt()).isEqualTo(3);
    var seen = fake.seen.getFirst();
    assertThat(seen.q("q"))
        .isEqualTo("(name contains 'inv') and 'fold\\'er' in parents and trashed = false");
    assertThat(seen.q("supportsAllDrives")).isEqualTo("true");
    assertThat(seen.q("fields")).contains("webViewLink");
    b.trashed = true;
    b.query = null;
    b.inFolder = null;
    run(b, "{}");
    assertThat(fake.seen.get(2).query()).doesNotContainKey("q");
  }

  @Test
  void getTakesTheIdFromAPath() throws Exception {
    fake.on("GET", "/drive/v3/files/f1", "{\"id\":\"f1\",\"name\":\"A\"}");
    assertThat(run(new B("get"), "{\"id\":\"f1\"}").payload().get("name").asString())
        .isEqualTo("A");
  }

  @Test
  void downloadPutsTheContentIntoAnAttachment() throws Exception {
    fake.on(
        "GET",
        "/drive/v3/files/f1",
        s ->
            "media".equals(s.q("alt"))
                ? new FakeGoogle.Answer(
                    200, "binary-data", Map.of("Content-Type", "application/pdf"))
                : FakeGoogle.Answer.ok(
                    "{\"id\":\"f1\",\"name\":\"report.pdf\",\"mimeType\":\"application/pdf\"}"));
    Message m = run(new B("download"), "{\"id\":\"f1\"}");
    assertThat(m.payload().get("name").asString()).isEqualTo("report.pdf");
    assertThat(new String(m.attachments().get("report.pdf").copyBytes(), StandardCharsets.UTF_8))
        .isEqualTo("binary-data");
    assertThat(m.attachments().get("report.pdf").contentType()).isEqualTo("application/pdf");
  }

  @Test
  void aGoogleDocumentIsExported() throws Exception {
    fake.on(
        "GET",
        "/drive/v3/files/d1",
        "{\"id\":\"d1\",\"name\":\"Plan\",\"mimeType\":\"application/vnd.google-apps.document\"}");
    fake.on(
        "GET",
        "/drive/v3/files/d1/export",
        s ->
            new FakeGoogle.Answer(
                200, "docx-bytes", Map.of("Content-Type", "application/octet-stream")));
    Message m = run(new B("download"), "{\"id\":\"d1\"}");
    assertThat(m.attachments()).containsKey("Plan.docx");
    assertThat(fake.seen("GET", "/drive/v3/files/d1/export").getFirst().q("mimeType"))
        .isEqualTo("application/vnd.openxmlformats-officedocument.wordprocessingml.document");
    var b = new B("download");
    b.exportAs = "pdf";
    Message pdf = run(b, "{\"id\":\"d1\"}");
    assertThat(pdf.attachments()).containsKey("Plan.pdf");
    assertThat(fake.seen("GET", "/drive/v3/files/d1/export").getLast().q("mimeType"))
        .isEqualTo("application/pdf");
  }

  @Test
  void uploadSendsMetadataAndContentAsMultipart() throws Exception {
    fake.on("POST", "/upload/drive/v3/files", "{\"id\":\"new1\",\"name\":\"a.txt\"}");
    var b = new B("upload");
    b.attachment = "a.txt";
    b.folder = "FOLDER";
    b.name = "Report {{payload.n}}.txt";
    var in =
        TestMessage.of("{\"n\":7}")
            .withAttachment("a.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8));
    Message m = run(b, in);
    assertThat(m.payload().get("id").asString()).isEqualTo("new1");
    var seen = fake.seen.getFirst();
    assertThat(seen.q("uploadType")).isEqualTo("multipart");
    assertThat(seen.headers().get("content-type")).startsWith("multipart/related; boundary=");
    assertThat(seen.text())
        .contains("{\"name\":\"Report 7.txt\",\"parents\":[\"FOLDER\"]}")
        .contains("Content-Type: text/plain")
        .contains("hello");
  }

  @Test
  void uploadWithAFileIdReplacesTheContent() throws Exception {
    fake.on("PATCH", "/upload/drive/v3/files/f9", "{\"id\":\"f9\"}");
    var b = new B("upload");
    b.attachment = "a.txt";
    b.fileId = "f9";
    run(b, TestMessage.of("{}").withAttachment("a.txt", "text/plain", new byte[] {1}));
    assertThat(fake.seen.getFirst().text()).contains("{}");
    assertThat(fake.seen("PATCH", "/upload/drive/v3/files/f9")).hasSize(1);
  }

  @Test
  void bigFilesUseAResumableUpload() throws Exception {
    Drive.resumableOver = 3;
    fake.on(
        "POST",
        "/upload/drive/v3/files",
        s ->
            new FakeGoogle.Answer(
                200,
                "",
                Map.of(
                    "Location",
                    "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=XYZ")));
    fake.on("PUT", "/upload/drive/v3/files", "{\"id\":\"big\"}");
    var b = new B("upload");
    b.attachment = "big.bin";
    Message m =
        run(
            b,
            TestMessage.of("{}")
                .withAttachment("big.bin", "application/octet-stream", new byte[] {1, 2, 3, 4, 5}));
    assertThat(m.payload().get("id").asString()).isEqualTo("big");
    assertThat(fake.seen.getFirst().q("uploadType")).isEqualTo("resumable");
    assertThat(fake.seen.getFirst().headers().get("x-upload-content-type"))
        .isEqualTo("application/octet-stream");
    assertThat(fake.seen.getLast().method()).isEqualTo("PUT");
    assertThat(fake.seen.getLast().q("upload_id")).isEqualTo("XYZ");
    assertThat(fake.seen.getLast().body()).containsExactly(1, 2, 3, 4, 5);
  }

  @Test
  void folderMoveCopyTrashDeleteShare() throws Exception {
    fake.on("POST", "/drive/v3/files", "{\"id\":\"fo1\"}");
    var f = new B("create-folder");
    f.name = "Invoices";
    f.folder = "root";
    run(f, "{}");
    assertThat(fake.seen.getFirst().json().toString())
        .isEqualTo(
            "{\"name\":\"Invoices\",\"mimeType\":\"application/vnd.google-apps.folder\",\"parents\":[\"root\"]}");

    fake.on("GET", "/drive/v3/files/f1", "{\"parents\":[\"old1\",\"old2\"]}");
    fake.on("PATCH", "/drive/v3/files/f1", "{\"id\":\"f1\"}");
    var mv = new B("move");
    mv.folder = "{{payload.dest}}";
    run(mv, "{\"id\":\"f1\",\"dest\":\"new1\"}");
    var patch = fake.seen("PATCH", "/drive/v3/files/f1").getFirst();
    assertThat(patch.q("addParents")).isEqualTo("new1");
    assertThat(patch.q("removeParents")).isEqualTo("old1,old2");

    fake.on("POST", "/drive/v3/files/f1/copy", "{\"id\":\"c1\"}");
    var cp = new B("copy");
    cp.name = "Copy";
    assertThat(run(cp, "{\"id\":\"f1\"}").payload().get("id").asString()).isEqualTo("c1");
    assertThat(
            fake.seen("POST", "/drive/v3/files/f1/copy").getFirst().json().get("name").asString())
        .isEqualTo("Copy");

    run(new B("trash"), "{\"id\":\"f1\"}");
    assertThat(fake.seen("PATCH", "/drive/v3/files/f1").getLast().json().toString())
        .isEqualTo("{\"trashed\":true}");

    fake.on("DELETE", "/drive/v3/files/f1", s -> new FakeGoogle.Answer(204, "", Map.of()));
    assertThat(run(new B("delete"), "{\"id\":\"f1\"}").payload().get("deleted").asBoolean())
        .isTrue();

    fake.on("POST", "/drive/v3/files/f1/permissions", "{\"id\":\"perm1\",\"role\":\"writer\"}");
    var sh = new B("share");
    sh.shareType = "user";
    sh.shareWith = "ann@x.com";
    sh.role = "writer";
    sh.tell = true;
    Message shared = run(sh, "{\"id\":\"f1\"}");
    assertThat(shared.payload().get("fileId").asString()).isEqualTo("f1");
    assertThat(shared.payload().get("permission").get("id").asString()).isEqualTo("perm1");
    var seen = fake.seen("POST", "/drive/v3/files/f1/permissions").getFirst();
    assertThat(seen.json().toString())
        .isEqualTo("{\"type\":\"user\",\"role\":\"writer\",\"emailAddress\":\"ann@x.com\"}");
    assertThat(seen.q("sendNotificationEmail")).isEqualTo("true");

    var anyone = new B("share");
    anyone.shareType = "anyone";
    run(anyone, "{\"id\":\"f1\"}");
    JsonNode body = fake.seen("POST", "/drive/v3/files/f1/permissions").getLast().json();
    assertThat(body.toString()).isEqualTo("{\"type\":\"anyone\",\"role\":\"reader\"}");
  }

  @Test
  void errorsAreGoogleCodeStatusMessage() {
    assertThatThrownBy(() -> run(new B("get"), "{\"id\":\"nope\"}"))
        .isInstanceOf(GoogleException.class)
        .hasMessageStartingWith("Google error 404 NOT_FOUND");
    assertThatThrownBy(() -> run(new B("get"), "{}")).hasMessage("'File id' is empty");
    var up = new B("upload");
    up.attachment = "x";
    assertThatThrownBy(() -> run(up, "{}")).hasMessage("The message has no attachment named 'x'");
    var share = new B("share");
    share.shareType = "user";
    assertThatThrownBy(() -> run(share, "{\"id\":\"f\"}"))
        .hasMessage("'Address or domain' is empty");
  }

  @Test
  void throttlingIsRetried() throws Exception {
    int[] n = {0};
    fake.on(
        "GET",
        "/drive/v3/files/f1",
        s ->
            n[0]++ < 3
                ? FakeGoogle.Answer.rate(403, "userRateLimitExceeded")
                : FakeGoogle.Answer.ok("{\"id\":\"f1\"}"));
    run(new B("get"), "{\"id\":\"f1\"}");
    assertThat(fake.sleeps).containsExactly(1000L, 2000L, 4000L);
  }
}
