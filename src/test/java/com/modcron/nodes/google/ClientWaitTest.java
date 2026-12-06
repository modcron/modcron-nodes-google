// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.NodeHost;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * Waits between the tries of a throttled call: a processing node waits with {@code
 * host.sleep}, a trigger with a wait its stop ends; never a plain sleep.
 */
class ClientWaitTest {

  @Test
  void aProcessingNodesClientWaitsWithHostSleep() throws Exception {
    try (FakeGoogle fake = new FakeGoogle()) {
      fake.on(
          "GET",
          "/x",
          s ->
              new FakeGoogle.Answer(
                  429,
                  "{\"error\":{\"code\":429,\"status\":\"RESOURCE_EXHAUSTED\"}}",
                  Map.of("Retry-After", "7")));
      List<Duration> slept = new CopyOnWriteArrayList<>();
      var host =
          new TestHost<>(new com.modcron.node.NoConfig()) {
            @Override
            public void sleep(Duration time) {
              slept.add(time);
            }

            @Override
            public String accessToken(String name) {
              return "t";
            }
          };
      GoogleClient g =
          Accounts.client(host, "acc", fake.base(), ms -> host.sleep(Duration.ofMillis(ms)));
      assertThatThrownBy(() -> g.json(Req.get("https://x.googleapis.com/x")))
          .isInstanceOf(GoogleException.class);
      assertThat(slept).hasSize(5).allMatch(d -> d.equals(Duration.ofSeconds(7)));
    }
  }

  @Test
  void theServersSourceGivesProcessingNodesHostSleepAndTriggersTheirOwnWait() throws Exception {
    // A trigger's host has no sleep: the server's source must not use it for a trigger's client.
    NodeHost<?> host = new TestHost<>(new com.modcron.node.NoConfig());
    GoogleClient.Sleeper wait = ms -> {};
    assertThat(Accounts.SERVER.client(host, "acc", wait)).isNotNull();
    assertThatThrownBy(() -> host.sleep(Duration.ofMillis(1)))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  /** A trigger stopped during a long throttled wait ends at once, with no failure or warning. */
  @Test
  void aTriggerStoppedDuringAWaitBetweenTriesEndsAtOnce() throws Exception {
    try (FakeGoogle fake = new FakeGoogle()) {
      FakeGmail mail = new FakeGmail(fake);
      ClientSource source =
          new ClientSource() {
            @Override
            public GoogleClient client(NodeHost<?> host, String service) {
              throw new AssertionError("a trigger must ask for a client with its own wait");
            }

            @Override
            public GoogleClient client(
                NodeHost<?> host, String service, GoogleClient.Sleeper wait) {
              throw new AssertionError("a trigger must ask for a client signed with its token");
            }

            @Override
            public GoogleClient client(
                NodeHost<?> host, String service, GoogleClient.Sleeper wait, TokenSource tokens) {
              return new GoogleClient(tokens, fake.base(), 3, wait);
            }
          };
      var node = new GmailIn(source);
      var h =
          new TestHost<>(
              new GmailIn.Config("acc", "INBOX", null, 60, "from-now", 50, false, false));
      h.recordFailures = true;
      node.start(h);
      long end = System.nanoTime() + 5_000_000_000L;
      while (h.contexts.isEmpty() && System.nanoTime() < end) {
        Thread.sleep(10);
      }
      mail.add("a@x.com", "s", "t", "INBOX");
      fake.on(
          "GET",
          FakeGmail.P + "/history",
          s ->
              new FakeGoogle.Answer(
                  429,
                  "{\"error\":{\"code\":429,\"status\":\"RESOURCE_EXHAUSTED\"}}",
                  Map.of("Retry-After", "60")));
      Thread poll = Thread.ofVirtual().start(() -> PollTicks.whenIdle(h, () -> node.tick(h)));
      Thread.sleep(300); // in its 60 s wait
      long t = System.nanoTime();
      node.stop(h);
      poll.join(5000);
      assertThat(poll.isAlive()).isFalse();
      assertThat((System.nanoTime() - t) / 1_000_000).isLessThan(2000);
      assertThat(h.failures).isEmpty();
      assertThat(h.logLines).noneMatch(l -> l.startsWith("warn:") || l.startsWith("error:"));
      assertThat(h.emitted).isEmpty();
    }
  }
}
