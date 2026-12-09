// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The time limit of a call bounds the answer's start (status and headers) only, and the body is
 * bound by an idle limit: the JDK's request timeout would also cut a long download that keeps
 * moving. A read that has waited for a byte for the whole limit is ended by closing the body, and
 * fails with {@link Stalled}; time between reads (our own waits) never counts.
 */
final class BodyTime {
  private BodyTime() {}

  /** A body that stopped coming for the whole limit. */
  static final class Stalled extends HttpTimeoutException {
    private static final long serialVersionUID = 1L;

    Stalled(String message) {
      super(message);
    }
  }

  /** Sends a request that has no timeout of its own, waiting for the answer's start up to {@code limit}. */
  static HttpResponse<InputStream> send(HttpClient client, HttpRequest request, Duration limit)
      throws IOException, InterruptedException {
    var call = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
    try {
      return call.get(limit.toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      call.cancel(true);
      throw new HttpTimeoutException("request timed out");
    } catch (InterruptedException e) {
      call.cancel(true);
      throw e;
    } catch (ExecutionException e) {
      Throwable c = e.getCause();
      if (c instanceof IOException io) {
        throw io;
      }
      throw new IOException(c == null ? e.getMessage() : c.getMessage(), c);
    }
  }

  /** The body, ended by closing it when no byte has come for {@code idle}. Close it when done. */
  static InputStream idle(InputStream in, Duration idle) {
    return new Idle(in, idle);
  }

  private static final class Idle extends FilterInputStream {
    private final Duration idle;
    private final Thread watchdog;
    /** When the read now blocked began (nanoTime, never 0); 0 while no read is waiting. */
    private volatile long blockedSince;
    private volatile boolean stalled;

    Idle(InputStream in, Duration idle) {
      super(in);
      this.idle = idle;
      this.watchdog =
          Thread.ofVirtual()
              .unstarted(
                  () -> {
                    try {
                      long poll = Math.max(10_000_000L, Math.min(200_000_000L, idle.toNanos() / 10));
                      while (true) {
                        long since = blockedSince;
                        long left = since == 0 ? poll : idle.toNanos() - (System.nanoTime() - since);
                        if (since != 0 && left <= 0 && blockedSince == since) {
                          stalled = true; // this very read has waited for a byte for the whole limit
                          try {
                            in.close();
                          } catch (IOException e) {
                            // closing to end the read
                          }
                          return;
                        }
                        Thread.sleep(Duration.ofNanos(Math.max(1_000_000L, Math.min(left, poll))));
                      }
                    } catch (InterruptedException e) {
                      // the body is done
                    }
                  });
      watchdog.start();
    }

    private IOException said(IOException e) {
      return stalled ? new Stalled("no more of the answer came for " + idle.toSeconds() + " s") : e;
    }

    @Override
    public int read() throws IOException {
      blockedSince = Math.max(1, System.nanoTime());
      try {
        return super.read();
      } catch (IOException e) {
        throw said(e);
      } finally {
        blockedSince = 0;
      }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      blockedSince = Math.max(1, System.nanoTime());
      try {
        return super.read(b, off, len);
      } catch (IOException e) {
        throw said(e);
      } finally {
        blockedSince = 0;
      }
    }

    @Override
    public void close() throws IOException {
      watchdog.interrupt();
      super.close();
    }
  }
}
