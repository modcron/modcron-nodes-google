// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.Logger;
import com.modcron.node.ScheduledRun;
import com.modcron.node.TriggerHost;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Ticks for tests that start a {@link PollingTrigger}. Its poll at start is a tick due at once
 * (on a test host, on a thread of its own), and a tick that finds a poll running is skipped (one worker, no parallel polls: the product is
 * right). A test that ticks right after it saw the poll begin, or its first effect, would lose the
 * tick on a loaded host: the poll is still finishing. These helpers give such a tick again until no
 * poll was running, and say when a tick is over. The skip says so in the node log, so a tick
 * skipped by a back-off (which says nothing) stands.
 */
final class PollTicks {
  private PollTicks() {}

  /** The debug line of a tick that found the poll before still running. */
  static final String BUSY = "Poll skipped: the poll before is still running";

  private static final Duration LIMIT = Duration.ofSeconds(10);

  private static final AtomicInteger FINISHED = new AtomicInteger();
  private static final AtomicInteger IN_FLIGHT = new AtomicInteger();

  /** Set by the log of the host, on the thread of the tick, when this tick was skipped as busy. */
  private static final ThreadLocal<boolean[]> SKIPPED =
      ThreadLocal.withInitial(() -> new boolean[1]);

  /** The tick of a patient host's schedule, given again while it finds the poll still running. */
  private static void whenIdle(Runnable tick) {
    long end = System.nanoTime() + LIMIT.toNanos();
    boolean[] skipped = SKIPPED.get();
    do {
      skipped[0] = false;
      tick.run();
      if (!skipped[0] || System.nanoTime() > end) {
        return;
      }
      try {
        Thread.sleep(5);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    } while (true);
  }

  /** One tick of a {@link TestHost} (what the engine would run), given again while busy. */
  static void whenIdle(TestHost<?> h, ScheduledRun run) {
    whenIdle(h, () -> h.tick.accept(run));
  }

  /** The same for any code that ticks the poller (such as {@code node.tick(h)}) on this host. */
  static void whenIdle(TestHost<?> h, Runnable tick) {
    String line = "debug: " + BUSY;
    long end = System.nanoTime() + LIMIT.toNanos();
    while (true) {
      long busy = h.logLines.stream().filter(line::equals).count();
      tick.run();
      if (h.logLines.stream().filter(line::equals).count() == busy || System.nanoTime() > end) {
        return;
      }
      try {
        Thread.sleep(5);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /**
   * The host with its schedule's ticks made patient (see the class doc), and counted: {@link
   * #finished} and {@link #awaitFinished}. For a node the engine's own host runs.
   */
  @SuppressWarnings("unchecked")
  static <C extends Record> TriggerHost<C> patient(TriggerHost<C> host) {
    return (TriggerHost<C>)
        Proxy.newProxyInstance(
            PollTicks.class.getClassLoader(),
            new Class<?>[] {TriggerHost.class},
            (proxy, m, args) -> {
              Object r = call(host, m, args);
              if (m.getName().equals("log") && args == null) {
                return logSeeing((Logger) r);
              }
              if (m.getName().equals("schedule") && args == null) {
                return scheduleOf(r);
              }
              return r;
            });
  }

  private static Object logSeeing(Logger log) {
    return Proxy.newProxyInstance(
        PollTicks.class.getClassLoader(),
        new Class<?>[] {Logger.class},
        (proxy, m, args) -> {
          if (m.getName().equals("debug") && BUSY.equals(args[0])) {
            SKIPPED.get()[0] = true;
          }
          return call(log, m, args);
        });
  }

  @SuppressWarnings("unchecked")
  private static Object scheduleOf(Object source) {
    return Proxy.newProxyInstance(
        PollTicks.class.getClassLoader(),
        new Class<?>[] {com.modcron.node.ScheduleSource.class},
        (proxy, m, args) -> {
          if (args != null && args.length > 0 && args[args.length - 1] instanceof Consumer<?> c) {
            Consumer<ScheduledRun> tick = (Consumer<ScheduledRun>) c;
            args = args.clone();
            args[args.length - 1] =
                (Consumer<ScheduledRun>)
                    run -> {
                      IN_FLIGHT.incrementAndGet();
                      try {
                        whenIdle(() -> tick.accept(run));
                      } finally {
                        IN_FLIGHT.decrementAndGet();
                        FINISHED.incrementAndGet();
                      }
                    };
          }
          return call(source, m, args);
        });
  }

  private static Object call(Object target, Method m, Object[] args) throws Throwable {
    try {
      return m.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }

  /** How many ticks of patient hosts have ended, in this JVM. */
  static int finished() {
    return FINISHED.get();
  }

  /** Waits until {@link #finished} is at least {@code n}. */
  static void awaitFinished(int n) throws InterruptedException {
    long end = System.nanoTime() + LIMIT.toNanos();
    while (FINISHED.get() < n && System.nanoTime() < end) {
      Thread.sleep(5);
    }
    if (FINISHED.get() < n) {
      throw new AssertionError("Only " + (FINISHED.get()) + " ticks ended, not " + n);
    }
  }

  /** Waits until no tick of a patient host is running. */
  static void awaitNoTickRunning() throws InterruptedException {
    long end = System.nanoTime() + LIMIT.toNanos();
    while (IN_FLIGHT.get() > 0 && System.nanoTime() < end) {
      Thread.sleep(5);
    }
  }
}
