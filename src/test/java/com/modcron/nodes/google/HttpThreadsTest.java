// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The shared HttpClient runs on virtual threads: a burst of calls adds no platform threads. */
class HttpThreadsTest {

  @Test
  void aBurstOfCallsDoesNotGrowThePlatformThreads() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext(
        "/",
        ex -> {
          try {
            Thread.sleep(50);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          byte[] body = "{}".getBytes();
          ex.sendResponseHeaders(200, body.length);
          ex.getResponseBody().write(body);
          ex.close();
        });
    server.start();
    try {
      var client =
          TestHttp.google(
              () -> "t", "http://127.0.0.1:" + server.getAddress().getPort(), 0, ms -> {});
      client.json(Req.get("https://x.googleapis.com/warm-up"));
      int before = platformThreads();
      AtomicInteger peak = new AtomicInteger(before);
      AtomicInteger ok = new AtomicInteger();
      List<Thread> callers = new ArrayList<>();
      for (int i = 0; i < 500; i++) {
        callers.add(
            Thread.ofVirtual()
                .start(() -> {
                  try {
                    client.json(Req.get("https://x.googleapis.com/burst"));
                    ok.incrementAndGet();
                  } catch (Exception e) {
                    // counted by ok
                  }
                  peak.accumulateAndGet(platformThreads(), Math::max);
                }));
      }
      for (Thread t : callers) {
        t.join();
      }
      assertThat(ok).hasValue(500);
      // The default executor made hundreds for a burst like this (277 for 1,000 calls).
      assertThat(peak.get() - before).isLessThan(40);
    } finally {
      server.stop(0);
    }
  }

  /**
   * The live platform threads, without the carriers of virtual threads: there are as many of those
   * as the host has processors, whatever the client does.
   */
  private static int platformThreads() {
    return (int)
        Thread.getAllStackTraces().keySet().stream()
            .filter(t -> !t.getClass().getName().endsWith("CarrierThread"))
            .count();
  }
}
