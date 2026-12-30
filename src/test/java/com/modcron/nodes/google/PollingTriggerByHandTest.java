// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.engine.Engine;
import com.modcron.engine.NodeTypeInfo;
import com.modcron.node.AlreadyBeingTriggered;
import com.modcron.node.NoConfig;
import com.modcron.node.NodeError;
import com.modcron.node.TriggerHost;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** A Google poller triggered by hand: the loop's lock, failures for the caller. */
class PollingTriggerByHandTest {

  /** Counts polls; a poll can be held, or made to fail. */
  static final class Probe extends PollingTrigger<NoConfig> {
    final AtomicInteger polls = new AtomicInteger();
    volatile CountDownLatch inPoll;
    volatile CountDownLatch release;
    volatile Exception failWith;

    @Override
    Duration interval(NoConfig config) {
      return Duration.ofHours(1);
    }

    @Override
    ClientSource clientSource() {
      return AccountOnly.source();
    }

    @Override
    java.util.List<String> placeKeys() {
      return java.util.List.of();
    }

    @Override
    String readAccount(GoogleClient g) {
      return "account-a";
    }

    @Override
    void callWithoutPlace(TriggerHost<NoConfig> host, GoogleClient g) {}

    @Override
    String service(NoConfig c) {

      return "acc";
    }

    @Override
    String place(TriggerHost<NoConfig> host) {
      return "here";
    }

    @Override
    void poll(TriggerHost<NoConfig> host) throws Exception {
      polls.incrementAndGet();
      if (inPoll != null) {
        inPoll.countDown();
        release.await(10, TimeUnit.SECONDS);
      }
      if (failWith != null) throw failWith;
    }
  }

  @Test
  void aPollRunningRefusesATriggerByHandWhichOtherwisePollsOnceNow() throws Exception {
    var p = new Probe();
    var h = new TestHost<>(new NoConfig());
    h.recordFailures = true;
    p.inPoll = new CountDownLatch(1);
    p.release = new CountDownLatch(1);
    p.start(h); // the loop polls at once, and is held there
    assertThat(p.inPoll.await(10, TimeUnit.SECONDS)).isTrue();
    assertThatThrownBy(() -> p.trigger(h, null))
        .isInstanceOf(AlreadyBeingTriggered.class)
        .hasMessage("It is already being triggered");
    p.inPoll = null;
    p.release.countDown();
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (true) {
      try {
        p.trigger(h, null);
        break;
      } catch (AlreadyBeingTriggered e) {
        if (System.nanoTime() > end) throw e;
        Thread.sleep(5);
      }
    }
    assertThat(p.polls).hasValue(2);
    p.stop(h);
    assertThatThrownBy(() -> p.trigger(h, null)).isInstanceOf(NodeError.class);
  }

  @Test
  void aFailedPollByHandIsThrownAndLoggedNeverFailsTheTrigger() {
    var p = new Probe();
    var h = new TestHost<>(new NoConfig());
    h.recordFailures = true;
    p.failWith = new GoogleException(401, "UNAUTHENTICATED", "unauthenticated", "Login required");
    for (int i = 0; i < PollingTrigger.GIVE_UP_AFTER + 1; i++) {
      assertThatThrownBy(() -> p.trigger(h, null)).isInstanceOf(NodeError.class);
    }
    p.failWith = new IllegalStateException("odd");
    assertThatThrownBy(() -> p.trigger(h, null))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("odd");
    assertThat(h.failures).isEmpty();
    assertThat(h.logLines).anyMatch(l -> l.contains("triggered by hand"));
  }

  @Test
  void theCatalogueSaysTheyCanBeTriggeredByHand() {
    Engine engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(GoogleAccount.class, GmailIn.class, CalendarIn.class, DriveIn.class)
            .build();
    engine.start();
    try {
      List<NodeTypeInfo> types = engine.monitor().nodeTypes();
      assertThat(types)
          .hasSize(3)
          .allMatch(NodeTypeInfo::triggerable)
          .allMatch(i -> i.description().contains("Can be triggered by hand: runs one poll now"));
    } finally {
      engine.shutdown(Duration.ZERO);
    }
  }
}
