// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Context;
import com.modcron.node.Message;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DriveInTest {
  FakeGoogle fake;
  DriveIn node;

  /** The changes the fake Drive holds: JSON of each change, numbered by position. */
  final List<String> changes = new ArrayList<>();

  boolean tokenGone;
  volatile boolean refused;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    node = new DriveIn(fake.source());
    fake.on(
        "GET",
        "/drive/v3/changes/startPageToken",
        s -> FakeGoogle.Answer.ok("{\"startPageToken\":\"" + changes.size() + "\"}"));
    fake.on(
        "GET",
        "/drive/v3/changes",
        s -> {
          if (tokenGone) {
            return FakeGoogle.Answer.error(400, "INVALID_ARGUMENT", "Invalid Value");
          }
          if (refused) {
            return FakeGoogle.Answer.error(403, "PERMISSION_DENIED", "No access");
          }
          int from = Integer.parseInt(s.q("pageToken"));
          int to = Math.min(changes.size(), from + 2);
          String items = String.join(",", changes.subList(from, to));
          return to < changes.size()
              ? FakeGoogle.Answer.ok(
                  "{\"nextPageToken\":\"" + to + "\",\"changes\":[" + items + "]}")
              : FakeGoogle.Answer.ok(
                  "{\"newStartPageToken\":\"" + to + "\",\"changes\":[" + items + "]}");
        });
  }

  @AfterEach
  void stop() {
    fake.close();
  }

  static String change(String id, String parent, boolean trashed, String created, String modified) {
    return "{\"changeType\":\"file\",\"fileId\":\""
        + id
        + "\",\"time\":\"2026-12-02T10:00:00.000Z\",\"file\":{\"id\":\""
        + id
        + "\",\"name\":\"n"
        + id
        + "\",\"parents\":[\""
        + parent
        + "\"],\"trashed\":"
        + trashed
        + ",\"createdTime\":\""
        + created
        + "\",\"modifiedTime\":\""
        + modified
        + "\"}}";
  }

  static final String T0 = "2026-12-01T10:00:00.000Z";
  static final String T1 = "2026-12-02T09:00:00.000Z";

  static DriveIn.Config cfg(String folder, boolean removed) {
    return new DriveIn.Config("acc", folder, null, removed, 60);
  }

  static List<String> got(TestHost<?> h) {
    return h.emitted.stream()
        .map(e ->
            ((Message) e[1]).payload().get("id").asString()
                + ":"
                + ((Message) e[1]).payload().get("change").asString())
        .toList();
  }

  @Test
  void startsFromNowThenSendsEachChangeOnceAcrossPages() throws Exception {
    changes.add(change("old", "p", false, T0, T0));
    var h = new TestHost<>(cfg(null, false));
    node.pollOnce(h);
    assertThat(h.emitted).isEmpty();
    changes.add(change("a", "p", false, T1, T1));
    changes.add(change("b", "p", false, T0, T1));
    changes.add(change("c", "p", false, T1, T1));
    node.pollOnce(h);
    assertThat(got(h)).containsExactly("a:created", "b:updated", "c:created");
    assertThat(h.context(Context.Level.NODE).get(DriveIn.CURSOR).get("pageToken").asString())
        .isEqualTo("4");
    node.pollOnce(h);
    assertThat(h.emitted).hasSize(3);
    assertThat(((Message) h.emitted.getFirst()[1]).payload().get("changedAt").asString())
        .isEqualTo("2026-12-02T10:00:00.000Z");
  }

  /** The flow backs up part-way through the changes: the rest come once, later, none twice. */
  @Test
  void aBackedUpFlowLosesNoChange() throws Exception {
    changes.add(change("old", "p", false, T0, T0));
    var h = new TestHost<>(cfg(null, false));
    node.pollOnce(h);
    changes.add(change("a", "p", false, T1, T1));
    changes.add(change("b", "p", false, T0, T1));
    changes.add(change("c", "p", false, T1, T1));
    h.backUpAfter(1, "the inbox of Output out is closed for want of memory");
    node.tick(h);
    node.tick(h);
    assertThat(got(h)).containsExactly("a:created");
    assertThat(h.alarm).startsWith("The server is busy (");
    h.backUpAfter(0, null);
    node.tick(h);
    assertThat(got(h)).containsExactly("a:created", "b:updated", "c:created");
    assertThat(h.alarm).isNull();
    node.tick(h);
    assertThat(h.emitted).hasSize(3);
  }

  @Test
  void triggeredByHandItPollsOnceNowAsALoopPollWould() throws Exception {
    changes.add(change("old", "p", false, T0, T0));
    var h = new TestHost<>(cfg(null, false));
    node.trigger(h, null);
    assertThat(h.emitted).isEmpty();
    changes.add(change("a", "p", false, T1, T1));
    node.trigger(h, null);
    assertThat(got(h)).containsExactly("a:created");
    node.pollOnce(h);
    assertThat(h.emitted).hasSize(1);
    assertThatThrownBy(() ->
            node.trigger(h, tools.jackson.databind.node.JsonNodeFactory.instance.objectNode()))
        .isInstanceOf(com.modcron.node.NodeError.class)
        .hasMessage("This trigger takes no payload");
    // A failed poll is the caller's: thrown, logged, the cursor kept, the trigger not failed.
    var cursor = h.context(Context.Level.NODE).get(DriveIn.CURSOR).deepCopy();
    refused = true;
    h.recordFailures = true;
    assertThatThrownBy(() -> node.trigger(h, null))
        .isInstanceOf(com.modcron.node.NodeError.class)
        .hasMessageContaining("No access");
    assertThat(h.failures).isEmpty();
    assertThat(h.context(Context.Level.NODE).get(DriveIn.CURSOR)).isEqualTo(cursor);
  }

  @Test
  void aFolderLimitsWhatIsSent() throws Exception {
    var h = new TestHost<>(cfg("inbox", false));
    node.pollOnce(h);
    changes.add(change("in", "inbox", false, T1, T1));
    changes.add(change("out", "elsewhere", false, T1, T1));
    node.pollOnce(h);
    assertThat(got(h)).containsExactly("in:created");
  }

  @Test
  void removedAndTrashedOnlyOnRequest() throws Exception {
    var quiet = new TestHost<>(cfg(null, false));
    var loud = new TestHost<>(cfg(null, true));
    node.pollOnce(quiet);
    node.pollOnce(loud);
    changes.add(change("t", "p", true, T0, T1));
    changes.add(
        "{\"changeType\":\"file\",\"removed\":true,\"fileId\":\"gone\",\"time\":\"2026-12-02T10:00:00.000Z\"}");
    node.pollOnce(quiet);
    node.pollOnce(loud);
    assertThat(quiet.emitted).isEmpty();
    assertThat(got(loud)).containsExactly("t:trashed", "gone:removed");
    assertThat(((Message) loud.emitted.getLast()[1]).payload().get("removed").asBoolean()).isTrue();
  }

  /** The poller rule: the same error at the same place 5 times in a row fails the trigger. */
  @Test
  void theSameErrorAtTheSamePageTokenFiveTimesFailsTheTrigger() throws Exception {
    var h = new TestHost<>(cfg(null, false));
    h.recordFailures = true;
    changes.add(change("a", "p", false, T1, T1));
    node.tick(h); // first run: page token 1
    fake.on(
        "GET", "/drive/v3/changes", s -> FakeGoogle.Answer.error(409, "ABORTED", "Backend Error"));
    for (int i = 0; i < PollingTrigger.GIVE_UP_AFTER; i++) {
      node.tick(h);
    }
    assertThat(h.failures)
        .singleElement()
        .extracting(Throwable::getMessage)
        .asString()
        .startsWith("Polling Google failed 5 times in a row at page token 1 with the same error:")
        .contains("Backend Error");
  }

  @Test
  void aRestartKeepsTheToken() throws Exception {
    var h = new TestHost<>(cfg(null, false));
    node.pollOnce(h);
    changes.add(change("a", "p", false, T1, T1));
    new DriveIn(fake.source()).pollOnce(h);
    assertThat(got(h)).containsExactly("a:created");
  }

  @Test
  void aRefusedTokenStartsAgainFromNow() throws Exception {
    var h = new TestHost<>(cfg(null, false));
    node.pollOnce(h);
    changes.add(change("lost", "p", false, T1, T1));
    tokenGone = true;
    node.pollOnce(h);
    tokenGone = false;
    assertThat(h.emitted).isEmpty();
    assertThat(h.logLines).anyMatch(l -> l.contains("starting from now"));
    changes.add(change("next", "p", false, T1, T1));
    node.pollOnce(h);
    assertThat(got(h)).containsExactly("next:created");
  }

  /** A 400 or 404 that persists used to start again from now at every poll. */
  @Test
  void aRefusedTokenStartsAgainOnceThenTheErrorFailsTheTriggerIfItPersists() throws Exception {
    var h = new TestHost<>(cfg(null, false));
    h.recordFailures = true;
    node.tick(h);
    tokenGone = true; // and it stays so: the error is not about the token
    node.tick(h);
    assertThat(h.logLines.stream().filter(l -> l.contains("starting from now"))).hasSize(1);
    String fresh =
        h.context(com.modcron.node.Context.Level.NODE)
            .get(DriveIn.CURSOR)
            .get("pageToken")
            .asString();
    for (int i = 1; i < PollingTrigger.GIVE_UP_AFTER; i++) {
      node.tick(h);
    }
    assertThat(h.failures).isEmpty();
    node.tick(h);
    assertThat(h.logLines.stream().filter(l -> l.contains("starting from now"))).hasSize(1);
    assertThat(
            h.context(com.modcron.node.Context.Level.NODE)
                .get(DriveIn.CURSOR)
                .get("pageToken")
                .asString())
        .isEqualTo(fresh);
    assertThat(h.failures)
        .singleElement()
        .extracting(Throwable::getMessage)
        .asString()
        .startsWith("Polling Google failed 5 times in a row at page token " + fresh)
        .contains("400");
  }

  @Test
  void aSharedDriveIsPassedOn() throws Exception {
    var h = new TestHost<>(new DriveIn.Config("acc", null, "SD1", false, 60));
    node.pollOnce(h);
    assertThat(fake.seen.getFirst().q("driveId")).isEqualTo("SD1");
  }
}
