// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.ScheduledRun;
import com.modcron.node.TriggerHost;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * A trigger's host whose schedule runs each of the engine's ticks on a thread of its own, as a
 * server does. The harness runs a tick on the thread that moves its clock, inside its schedule's
 * lock, so a tick waiting for room in an emit would hold up the engine's close of the schedule at
 * a stop; on a server it cannot. The ticks still come from the engine's schedule, at its times.
 */
final class ServerTicks {
  private ServerTicks() {}

  /** The thread of the latest tick begun. */
  static final AtomicReference<Thread> LAST = new AtomicReference<>();

  @SuppressWarnings("unchecked")
  static <C extends Record> TriggerHost<C> of(TriggerHost<C> host) {
    return (TriggerHost<C>)
        Proxy.newProxyInstance(
            ServerTicks.class.getClassLoader(),
            new Class<?>[] {TriggerHost.class},
            (proxy, m, args) -> {
              Object r = call(host, m, args);
              return m.getName().equals("schedule") && args == null ? scheduleOf(r) : r;
            });
  }

  @SuppressWarnings("unchecked")
  private static Object scheduleOf(Object source) {
    return Proxy.newProxyInstance(
        ServerTicks.class.getClassLoader(),
        new Class<?>[] {com.modcron.node.ScheduleSource.class},
        (proxy, m, args) -> {
          if (args != null && args.length > 0 && args[args.length - 1] instanceof Consumer<?> c) {
            Consumer<ScheduledRun> tick = (Consumer<ScheduledRun>) c;
            args = args.clone();
            args[args.length - 1] =
                (Consumer<ScheduledRun>)
                    run ->
                        LAST.set(
                            Thread.ofVirtual().name("server-tick").start(() -> tick.accept(run)));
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

  /** Waits up to 20 s for the latest tick's thread to wait (for room in an emit) and stay so. */
  static Thread awaitWaiting() throws InterruptedException {
    long end = System.nanoTime() + java.time.Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < end) {
      Thread p = LAST.get();
      if (p != null && waiting(p)) {
        Thread.sleep(500); // still there: it waits for room in the held node
        if (LAST.get() == p && waiting(p)) {
          return p;
        }
      }
      Thread.sleep(20);
    }
    return null;
  }

  private static boolean waiting(Thread t) {
    Thread.State s = t.getState();
    return s == Thread.State.TIMED_WAITING || s == Thread.State.WAITING;
  }
}
