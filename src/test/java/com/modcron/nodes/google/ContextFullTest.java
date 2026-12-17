// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Context;
import com.modcron.node.ContextFull;
import com.modcron.node.Message;
import com.modcron.nodes.google.FakeGoogle.Answer;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A refused context write (ContextFull) in the Google pollers: the place stays, the
 * node's alarm says the context is full, the failure is not counted towards the 5-in-a-row rule,
 * and no item is lost or sent twice across the episode. The harness's engine has a tiny share
 * (contextBytes); a ballast key fills it.
 */
class ContextFullTest {
  static final Instant T0 = Instant.parse("2026-12-05T00:00:00Z");

  static JsonNode text(int chars) {
    return tools.jackson.databind.node.JsonNodeFactory.instance.stringNode("x".repeat(chars));
  }

  /** Fills the node's context to the brim: after this, any growth is refused. */
  static void fill(NodeHarness h) {
    var ops = h.engine().operate();
    int lo = 0;
    int hi = 1 << 20;
    while (lo < hi) {
      int mid = (lo + hi + 1) / 2;
      try {
        ops.setContext("test", Context.Level.NODE, NodeHarness.NODE_ID, "ballast", text(mid));
        lo = mid;
      } catch (ContextFull e) {
        hi = mid - 1;
      }
    }
  }

  static void unfill(NodeHarness h) {
    h.engine().operate().deleteContext("test", Context.Level.NODE, NodeHarness.NODE_ID, "ballast");
  }

  static void tick(NodeHarness h) throws InterruptedException {
    h.advance(Duration.ofSeconds(60));
    PollerMatrixTest.settle(h);
    Thread.sleep(150); // what the poll sent reaches the output
  }

  static String change(String id) {
    return "{\"fileId\":\""
        + id
        + "\",\"time\":\"2026-12-05T00:00:01Z\",\"file\":{\"id\":\""
        + id
        + "\",\"parents\":[\"p\"]}}";
  }

  @Test
  void driveInKeepsItsPlaceAndSendsNothingTwiceWhileTheContextIsFull() throws Exception {
    String svc = "acc-" + UUID.randomUUID();
    String longToken = "n".repeat(300); // a longer place than the one saved
    try (FakeGoogle fake = new FakeGoogle()) {
      PollerMatrixTest.FAKES.put(svc, fake);
      fake.on(
          "GET", "/drive/v3/changes/startPageToken", s -> Answer.ok("{\"startPageToken\":\"1\"}"));
      fake.on(
          "GET",
          "/drive/v3/changes",
          s ->
              s.q("pageToken").equals("1")
                  ? Answer.ok(
                      "{\"nextPageToken\":\""
                          + longToken
                          + "\",\"changes\":["
                          + change("f1")
                          + ","
                          + change("f2")
                          + "]}")
                  : Answer.ok("{\"newStartPageToken\":\"2\",\"changes\":[" + change("f3") + "]}"));
      try (NodeHarness h =
          NodeHarness.of(PollerMatrixTest.TDriveIn.class)
              .config(Map.of("service", svc, "pollSeconds", 60))
              .service(svc, new GoogleAccount("cid", "secret", null))
              .startingAt(T0)
              .accessToken(svc, "tok")
              .contextBytes(64 * 1024)
              .start()) {
        h.advance(Duration.ZERO); // the poll at start: a tick due at once
        PollerMatrixTest.awaitCursor(h); // the first run saved page token 1
        fill(h);

        // Six polls (the rule fails a stuck trigger after 5 in a row): f1 and f2 are sent once,
        // saving the place is refused each time.
        for (int i = 0; i < 6; i++) {
          tick(h);
          assertThat(h.alarm()).as("poll " + i).isNotNull();
          assertThat(h.alarm().text()).containsIgnoringCase("context is full");
          assertThat(h.alarm().text()).contains("the trigger's place could not be saved");
          assertThat(h.context(Context.Level.NODE).get(DriveIn.CURSOR).path("pageToken").asString())
              .as("the place has not moved")
              .isEqualTo("1");
          assertThat(ids(h)).as("poll " + i).containsExactly("f1", "f2");
          assertThat(h.report().crashes()).as("never counted as stuck").isZero();
        }

        // Room again: the place moves, f3 follows, the alarm ends.
        unfill(h);
        tick(h);
        assertThat(h.alarm()).isNull();
        assertThat(h.context(Context.Level.NODE).get(DriveIn.CURSOR).path("pageToken").asString())
            .isEqualTo("2");
        assertThat(ids(h)).containsExactly("f1", "f2", "f3");
        assertThat(h.report().crashes()).isZero();
      }
    } finally {
      PollerMatrixTest.FAKES.remove(svc);
    }
  }

  static List<String> ids(NodeHarness h) {
    return h.received("out").stream().map(m -> m.payload().path("id").asString()).toList();
  }

  /** A host whose context refuses a write of one key while {@code refuse} is true. */
  static final class RefusingHost extends TestHost<GmailIn.Config> {
    volatile String refuseKey;

    RefusingHost(GmailIn.Config c) {
      super(c);
    }

    @Override
    public Context context(Context.Level level) {
      Context inner = super.context(level);
      return new Context() {
        public JsonNode get(String key) {
          return inner.get(key);
        }

        public void set(String key, JsonNode value) {
          if (key.equals(refuseKey)) {
            throw new ContextFull("context is full (test): " + key);
          }
          inner.set(key, value);
        }

        public void delete(String key) {
          inner.delete(key);
        }

        public JsonNode update(String key, java.util.function.UnaryOperator<JsonNode> change) {
          return inner.update(key, change);
        }

        public java.util.Set<String> keys() {
          return inner.keys();
        }
      };
    }
  }

  /**
   * Gmail In: a mail is sent, then the note of it in the recent ids is refused. The poll ends with
   * the alarm up and the place where it was; the next polls do not send the mail again, and when
   * room is back the place moves past it and the alarm ends.
   */
  @Test
  void gmailInDoesNotSendAMailTwiceWhenItsNoteIsRefused() throws Exception {
    try (FakeGoogle fake = new FakeGoogle()) {
      var mail = new FakeGmail(fake);
      var node = new GmailIn(fake.source());
      var h =
          new RefusingHost(
              new GmailIn.Config("acc", "INBOX", null, 60, "from-now", 50, false, false));
      mail.add("a@x.com", "old", "t", "INBOX");
      node.pollOnce(h); // the first run
      mail.add("a@x.com", "new1", "t", "INBOX");
      mail.add("a@x.com", "new2", "t", "INBOX");
      h.refuseKey = GmailIn.RECENT;
      // The first poll sends m2 and its note is refused; the second goes on past m2 (not sent
      // again) to m3, whose note is refused too: the place stays on it, the alarm is up.
      for (int i = 0; i < 2; i++) {
        node.tick(h);
        assertThat(h.alarm).as("poll " + i).startsWith("Context is full");
        assertThat(sent(h)).as("poll " + i).isEqualTo(i == 0 ? List.of("m2") : List.of("m2", "m3"));
        assertThat(h.context(Context.Level.NODE).get(GmailIn.CURSOR).path("done").asInt())
            .as("the place has not moved past the last mail")
            .isEqualTo(i);
      }
      // Still full: both are known from memory, so nothing is sent again and the place moves.
      for (int i = 0; i < 4; i++) {
        node.tick(h);
        assertThat(sent(h)).as("poll " + (i + 2)).containsExactly("m2", "m3");
      }
      // Nothing left to send: the place is idle again, with no pending mail.
      assertThat(h.context(Context.Level.NODE).get(GmailIn.PENDING)).isNull();
      h.refuseKey = null;
      mail.add("a@x.com", "new3", "t", "INBOX");
      node.tick(h);
      assertThat(sent(h)).containsExactly("m2", "m3", "m4");
      assertThat(h.alarm).isNull();
      assertThat(h.context(Context.Level.NODE).get(GmailIn.RECENT).toString())
          .contains("m2", "m3", "m4");
    }
  }

  static List<String> sent(TestHost<?> h) {
    return h.emitted.stream().map(e -> ((Message) e[1]).payload().path("id").asString()).toList();
  }
}
