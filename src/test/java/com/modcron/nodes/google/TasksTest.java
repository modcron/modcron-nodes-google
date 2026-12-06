// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TasksTest {
  static final Clock NOW = Clock.fixed(Instant.parse("2026-12-02T10:00:00Z"), ZoneOffset.UTC);

  /** A host whose clock reads {@link #NOW}. */
  static <C extends Record> TestHost<C> host(C config) {
    var h = new TestHost<>(config);
    h.clock = NOW;
    return h;
  }
  static final String L = "/tasks/v1/lists/@default";
  FakeGoogle fake;
  Tasks node;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    node = new Tasks(fake.source());
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  static class B {
    String op, listId, taskId = "{{payload.id}}", title, notes, due, parent;
    Boolean done = false;
    Integer limit;

    B(String op) {
      this.op = op;
    }

    Tasks.Config build() {
      return new Tasks.Config(
          "acc", op, listId, taskId, title, notes, due, parent, done, limit, null);
    }
  }

  Message run(B b, String payload) throws Exception {
    return node.onMessage(TestMessage.of(payload), host(b.build()))
        .emissions()
        .getFirst()
        .message();
  }

  @Test
  void listsAndCreateList() throws Exception {
    fake.on("GET", "/tasks/v1/users/@me/lists", "{\"items\":[{\"id\":\"l1\"}]}");
    assertThat(run(new B("lists"), "{}").payload().get("count").asInt()).isEqualTo(1);
    fake.on("POST", "/tasks/v1/users/@me/lists", "{\"id\":\"l2\",\"title\":\"Shop\"}");
    var b = new B("create-list");
    b.title = "Shop";
    assertThat(run(b, "{}").payload().get("id").asString()).isEqualTo("l2");
  }

  @Test
  void listFollowsPagesAndHidesCompletedByDefault() throws Exception {
    fake.on(
        "GET",
        L + "/tasks",
        s ->
            s.q("pageToken") == null
                ? FakeGoogle.Answer.ok("{\"items\":[{\"id\":\"1\"}],\"nextPageToken\":\"p\"}")
                : FakeGoogle.Answer.ok("{\"items\":[{\"id\":\"2\"}]}"));
    var b = new B("list");
    b.limit = 0;
    assertThat(run(b, "{}").payload().get("count").asInt()).isEqualTo(2);
    assertThat(fake.seen.getFirst().q("showCompleted")).isEqualTo("false");
    b.done = true;
    run(b, "{}");
    assertThat(fake.seen.getLast().q("showCompleted")).isEqualTo("true");
    assertThat(fake.seen.getLast().q("showHidden")).isEqualTo("true");
  }

  @Test
  void createWithADueDayAndAParent() throws Exception {
    fake.on("POST", L + "/tasks", "{\"id\":\"t1\"}");
    var b = new B("create");
    b.title = "Buy {{payload.what}}";
    b.notes = "soon";
    b.due = "tomorrow";
    b.parent = "p1";
    Message m = run(b, "{\"what\":\"milk\"}");
    assertThat(m.payload().get("id").asString()).isEqualTo("t1");
    var seen = fake.seen.getFirst();
    assertThat(seen.json().toString())
        .isEqualTo(
            "{\"title\":\"Buy milk\",\"notes\":\"soon\",\"due\":\"2026-12-03T00:00:00.000Z\"}");
    assertThat(seen.q("parent")).isEqualTo("p1");
    assertThatThrownBy(() -> run(new B("create"), "{}")).hasMessage("'Title' is empty");
  }

  @Test
  void updateCompleteGetDeleteClear() throws Exception {
    fake.on("PATCH", L + "/tasks/t1", "{\"id\":\"t1\"}");
    var u = new B("update");
    u.title = "New";
    run(u, "{\"id\":\"t1\"}");
    assertThat(fake.seen("PATCH", L + "/tasks/t1").getFirst().json().toString())
        .isEqualTo("{\"title\":\"New\"}");
    assertThatThrownBy(() -> run(new B("update"), "{\"id\":\"t1\"}"))
        .hasMessageContaining("Nothing to change");

    run(new B("complete"), "{\"id\":\"t1\"}");
    assertThat(fake.seen("PATCH", L + "/tasks/t1").getLast().json().toString())
        .isEqualTo("{\"status\":\"completed\"}");

    fake.on("GET", L + "/tasks/t1", "{\"id\":\"t1\",\"status\":\"completed\"}");
    assertThat(run(new B("get"), "{\"id\":\"t1\"}").payload().get("status").asString())
        .isEqualTo("completed");

    fake.on("DELETE", L + "/tasks/t1", s -> new FakeGoogle.Answer(204, "", Map.of()));
    assertThat(run(new B("delete"), "{\"id\":\"t1\"}").payload().get("deleted").asBoolean())
        .isTrue();

    fake.on("POST", L + "/clear", s -> new FakeGoogle.Answer(204, "", Map.of()));
    assertThat(run(new B("clear"), "{}").payload().get("listId").asString()).isEqualTo("@default");
  }

  @Test
  void aNamedListAndErrors() throws Exception {
    fake.on("GET", "/tasks/v1/lists/abc/tasks/t9", "{\"id\":\"t9\"}");
    var b = new B("get");
    b.listId = "{{payload.list}}";
    assertThat(run(b, "{\"list\":\"abc\",\"id\":\"t9\"}").payload().get("id").asString())
        .isEqualTo("t9");
    assertThatThrownBy(() -> run(new B("get"), "{\"id\":\"missing\"}"))
        .isInstanceOf(GoogleException.class)
        .hasMessageStartingWith("Google error 404 NOT_FOUND");
    var bad = new B("create");
    bad.title = "x";
    bad.due = "someday";
    assertThatThrownBy(() -> run(bad, "{}")).hasMessageContaining("not a time I understand");
  }
}
