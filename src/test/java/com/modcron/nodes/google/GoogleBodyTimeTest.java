// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The call's time limit bounds the answer's start; a download is bound only by an idle limit, so a
 * long download that keeps moving is read whole, and one that stops coming is ended in words.
 */
class GoogleBodyTimeTest {
  HttpServer server;
  volatile boolean stall;

  @BeforeEach
  void up() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext(
        "/",
        x -> {
          x.sendResponseHeaders(200, 0); // of unknown length
          try (var out = x.getResponseBody()) {
            for (int i = 0; i < 10; i++) {
              out.write(new byte[1024]);
              out.flush();
              Thread.sleep(stall ? 60_000 : 330);
            }
          } catch (Exception e) {
            // the client went
          }
        });
    server.start();
  }

  @AfterEach
  void down() {
    server.stop(0);
  }

  GoogleClient client() {
    return TestHttp.google(
        () -> "tok",
        "http://127.0.0.1:" + server.getAddress().getPort(),
        0,
        ms -> {},
        Duration.ofSeconds(1));
  }

  Req download() {
    return new Req(
        "GET",
        "https://www.googleapis.com/drive/v3/files/x",
        java.util.Map.of(),
        java.util.Map.of(),
        null,
        null,
        Req.DOWNLOAD_MAX);
  }

  @Test
  void aSteadyDownloadLongerThanTheTimeLimitIsReadWhole() throws Exception {
    // 10 KiB over about 3.3 s with a limit of 1 s: every pause is shorter than the limit
    assertThat(client().send(download()).body()).hasSize(10 * 1024);
  }

  @Test
  void aDownloadThatStopsComingIsEndedInWordsAfterTheIdleLimit() {
    stall = true;
    long t0 = System.nanoTime();
    assertThatThrownBy(() -> client().send(download()))
        .isInstanceOf(NoAnswer.class) // so a trigger takes it as "cannot be reached"
        .hasMessageContaining("stopped sending the answer")
        .hasMessageContaining("no more of the answer came for 1 s");
    assertThat((System.nanoTime() - t0) / 1_000_000).isBetween(900L, 6_000L);
  }
}
