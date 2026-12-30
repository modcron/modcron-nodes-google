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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DriveInTest {
  FakeGoogle fake;
  DriveIn node;

  /** The changes the fake Drive holds: JSON of each change, numbered by position. */
  final List<String> changes = new ArrayList<>();

  boolean tokenGone;

  /** The status of a refusal. */
  int refusal = 400;

  /** Not 0: page token 0 is refused once, then answered with this status; others are taken. */
  int thenAnswers;

  int savedSeen;

  /** No new page token is given either. */
  boolean noNewToken;

  /** Refuses the next changes call only. */
  boolean refuseOnce;

  /** Page tokens below this one are refused. */
  int goneBefore;
  volatile boolean refused;

  @BeforeEach
  void start() throws Exception {
    fake = new FakeGoogle();
    node = new DriveIn(fake.source());
    fake.on(
        "GET",
        "/drive/v3/changes/startPageToken",
        s ->
            noNewToken
                ? FakeGoogle.Answer.error(404, "NOT_FOUND", "Shared drive not found")
                : FakeGoogle.Answer.ok("{\"startPageToken\":\"" + changes.size() + "\"}"));
    fake.on(
        "GET",
        "/drive/v3/changes",
        s -> {
          boolean once = refuseOnce;
          refuseOnce = false;
          if (tokenGone || once || Integer.parseInt(s.q("pageToken")) < goneBefore) {
            return FakeGoogle.Answer.error(refusal, "REFUSED", "Invalid Value");
          }
          if (thenAnswers != 0 && s.q("pageToken").equals("0")) {
            // the saved page token: refused at first, then this
            int code = savedSeen++ == 0 ? refusal : thenAnswers;
            return FakeGoogle.Answer.error(code, "X", "answer " + code);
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
    assertThat(h.alarm).startsWith("Polling Google was refused room");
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

  @Test
  void aNotNowAtTheSamePageTokenNeverStopsTheTrigger() throws Exception {
    var h = new TestHost<>(cfg(null, false));
    h.recordFailures = true;
    changes.add(change("a", "p", false, T1, T1));
    node.tick(h); // first run: page token 1
    fake.on(
        "GET", "/drive/v3/changes", s -> FakeGoogle.Answer.error(409, "ABORTED", "Backend Error"));
    for (int i = 0; i < 2 * PollingTrigger.GIVE_UP_AFTER; i++) {
      node.tick(h);
      assertThat(h.alarm)
          .startsWith("Test node has had no usable answer from Google since")
          .contains("Backend Error");
      h.advance(PollingTrigger.MAX_OUTAGE_WAIT);
    }
    assertThat(h.failures).isEmpty();
  }

  @Test
  void aRestartKeepsTheToken() throws Exception {
    var h = new TestHost<>(cfg(null, false));
    node.pollOnce(h);
    changes.add(change("a", "p", false, T1, T1));
    new DriveIn(fake.source()).pollOnce(h);
    assertThat(got(h)).containsExactly("a:created");
  }

  @ParameterizedTest(name = "status {0}")
  @ValueSource(ints = {400, 404})
  void aTokenGoogleNoLongerTakesStartsAgainFromNow(int status) throws Exception {
    refusal = status;
    var h = new TestHost<>(cfg(null, false));
    node.pollOnce(h);
    changes.add(change("lost", "p", false, T1, T1));
    goneBefore = 1; // page token 0 is refused, a new one is taken
    node.pollOnce(h);
    assertThat(h.emitted).isEmpty();
    assertThat(h.logLines).anyMatch(l -> l.contains("starting from now"));
    changes.add(change("next", "p", false, T1, T1));
    node.pollOnce(h);
    assertThat(got(h)).containsExactly("next:created");
  }

  /**
   * A 400 or 404 that is not about the token used to replace the saved place at once, so what
   * changed until Google answered again was never sent.
   */
  @ParameterizedTest(name = "status {0}, no new token either: {1}")
  @CsvSource({"400, false", "404, false", "404, true"})
  void aRefusalOfEveryTokenKeepsThePlaceAndLosesNothing(int status, boolean noNew)
      throws Exception {
    refusal = status;
    var h = new TestHost<>(cfg(null, false));
    h.recordFailures = true;
    node.tick(h);
    changes.add(change("before", "p", false, T1, T1));
    tokenGone = true;
    noNewToken = noNew;
    for (int i = 0; i < 2 * PollingTrigger.GIVE_UP_AFTER; i++) {
      node.tick(h);
      assertThat(h.alarm).startsWith("Google refuses what this node asks for").contains("" + status);
      changes.add(change("during" + i, "p", false, T1, T1));
      h.advance(PollingTrigger.MAX_OPERATOR_WAIT);
    }
    assertThat(h.logLines).noneMatch(l -> l.contains("starting from now"));
    assertThat(h.logLines)
        .anyMatch(l -> l.startsWith("warn: Polling Google failed at page token 0 "));
    assertThat(h.failures).isEmpty();
    tokenGone = false;
    noNewToken = false;
    node.tick(h);
    assertThat(got(h)).hasSize(11).startsWith("before:created", "during0:created");
    assertThat(h.alarm).isNull();
  }

  /** The refusal ends while the new token is tried: the saved one is good, and its changes go out. */
  @Test
  void aRefusalThatEndsWhileTheNewTokenIsTriedSendsWhatIsNewSinceTheSavedPlaceOnce()
      throws Exception {
    var h = new TestHost<>(cfg(null, false));
    node.pollOnce(h);
    for (String id : List.of("a", "b", "c")) { // two pages
      changes.add(change(id, "p", false, T1, T1));
    }
    refuseOnce = true;
    node.pollOnce(h);
    assertThat(got(h)).containsExactly("a:created", "b:created", "c:created");
    assertThat(savedPageToken(h)).isEqualTo("3");
    assertThat(h.logLines).noneMatch(l -> l.contains("starting from now"));
    changes.add(change("d", "p", false, T1, T1));
    node.pollOnce(h);
    assertThat(got(h)).hasSize(4).endsWith("d:created");
  }

  /** Only a second refusal of the saved token gives it up: any other failure says nothing of it. */
  @ParameterizedTest(name = "status {0}")
  @ValueSource(ints = {503, 429, 403, 401, FakeGoogle.Answer.DROPPED})
  void aFailureOfTheSecondTryOfTheSavedTokenKeepsThePlace(int status) throws Exception {
    var h = new TestHost<>(cfg(null, false));
    node.tick(h);
    changes.add(change("a", "p", false, T1, T1));
    thenAnswers = status;
    node.tick(h);
    assertThat(savedPageToken(h)).isEqualTo("0");
    assertThat(h.alarm)
        .contains(status == FakeGoogle.Answer.DROPPED ? "has not reached Google" : "" + status);
    assertThat(h.logLines).noneMatch(l -> l.contains("starting from now"));
    thenAnswers = 0;
    h.advance(PollingTrigger.MAX_OUTAGE_WAIT);
    node.tick(h);
    assertThat(got(h)).containsExactly("a:created");
  }

  private static String savedPageToken(TestHost<?> h) {
    return h.context(Context.Level.NODE).get(DriveIn.CURSOR).get("pageToken").asString();
  }

  @Test
  void aSharedDriveIsPassedOn() throws Exception {
    var h = new TestHost<>(new DriveIn.Config("acc", null, "SD1", false, 60));
    node.pollOnce(h);
    assertThat(fake.seen.getFirst().q("driveId")).isEqualTo("SD1");
  }
}
