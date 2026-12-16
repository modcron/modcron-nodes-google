// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.Context;
import com.modcron.node.HttpHandler;
import com.modcron.node.HttpReply;
import com.modcron.node.HttpSource;
import com.modcron.node.Logger;
import com.modcron.node.Message;
import com.modcron.node.NodeControl;
import com.modcron.node.NodeError;
import com.modcron.node.NodeInfo;
import com.modcron.node.OutputInfo;
import com.modcron.node.PendingReply;
import com.modcron.node.Registration;
import com.modcron.node.ScheduleSource;
import com.modcron.node.ScheduledRun;
import com.modcron.node.TriggerHost;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** A fake engine handle for tests: records what the node did. */
class TestHost<C extends Record> implements TriggerHost<C> {
  final C config;
  final List<String> logLines = new java.util.concurrent.CopyOnWriteArrayList<>();
  final List<Object[]> emitted = new java.util.concurrent.CopyOnWriteArrayList<>();
  final List<HttpReply> replies = new ArrayList<>();
  final Map<String, String> secrets = new LinkedHashMap<>();
  final Map<Context.Level, Map<String, JsonNode>> contexts =
      new java.util.EnumMap<>(Context.Level.class);
  boolean disabled;

  /** What the server's outbound proxy and trusted certificates would be, as the engine sets them. */
  java.net.ProxySelector proxy;

  javax.net.ssl.SSLContext trusted;

  @Override
  public java.net.http.HttpClient.Builder httpClient() {
    var b = java.net.http.HttpClient.newBuilder();
    if (proxy != null) b.proxy(proxy);
    if (trusted != null) b.sslContext(trusted);
    return b;
  }

  /**
   * What {@code now()} reads, as the engine's clock would: real time unless a test sets it (for
   * example {@code Clock.fixed}) or moves it with {@link #advance}.
   */
  java.time.Clock clock = java.time.Clock.systemUTC();

  // Captured registrations.
  String listenMethod;
  String listenPath;
  HttpHandler httpHandler;
  boolean registrationClosed;
  Duration every;
  String cronExpression;
  ZoneId cronZone;
  Consumer<ScheduledRun> tick;
  java.time.Instant lastRun;

  TestHost(C config) {
    this.config = config;
  }

  public C config() {
    return config;
  }

  @Override
  public java.time.Instant now() {
    return clock.instant();
  }

  /** Fixes the clock at {@code now() + by}. */
  void advance(Duration by) {
    clock = java.time.Clock.fixed(clock.instant().plus(by), java.time.ZoneOffset.UTC);
  }

  public NodeInfo node() {
    return new NodeInfo("n1", "Test node", "test", "f1", "Flow", "ns1", "Namespace");
  }

  public Logger log() {
    return new Logger() {
      public void debug(String m) {
        logLines.add("debug: " + m);
      }

      public void info(String m) {
        logLines.add("info: " + m);
      }

      public void warn(String m) {
        logLines.add("warn: " + m);
      }

      public void error(String m, Throwable t) {
        logLines.add("error: " + m);
      }
    };
  }

  public Context context(Context.Level level) {
    Map<String, JsonNode> map = contexts.computeIfAbsent(level, l -> new LinkedHashMap<>());
    return new Context() {
      public JsonNode get(String key) {
        return map.get(key);
      }

      public void set(String key, JsonNode value) {
        map.put(key, value);
      }

      public void delete(String key) {
        map.remove(key);
      }

      public JsonNode update(String key, UnaryOperator<JsonNode> change) {
        JsonNode n = change.apply(map.get(key));
        map.put(key, n);
        return n;
      }

      public Set<String> keys() {
        return new LinkedHashSet<>(map.keySet());
      }
    };
  }

  public String variable(String name) {
    return null;
  }

  public String secret(String name) {
    return secrets.get(name);
  }

  public List<OutputInfo> outputs() {
    return List.of();
  }

  public void reply(Message message, HttpReply reply) throws NodeError {
    PendingReply handle = ((TestMessage) message).replyHandle();
    if (handle == null) {
      throw new NodeError("This message has no HTTP request to answer");
    }
    if (!handle.send(reply)) {
      throw new NodeError("Already answered");
    }
  }

  public NodeControl control() {
    throw new IllegalStateException();
  }

  public JsonNodeFactory json() {
    return JsonNodeFactory.instance;
  }

  public Message newMessage(JsonNode payload) {
    return new TestMessage(payload, Set.of(), 5, List.of(), null);
  }

  /** Not null: every emit is refused with these words, as the engine does when the flow is backed up. */
  volatile String backedUp;

  /** Not null: runs just before an emit is refused (e.g. a stop, as when the stop ended the wait). */
  volatile Runnable beforeRefusal;

  private volatile String backedUpAfter;
  private volatile int takeUntil;

  /** The flow backs up after it has taken this many more messages; null words: it takes all again. */
  void backUpAfter(int more, String words) {
    takeUntil = emitted.size() + more;
    backedUpAfter = words;
  }

  public void emit(String output, Message message) {
    if (disabled) {
      throw new com.modcron.node.TriggerDisabled("disabled");
    }
    if (backedUp != null) {
      Runnable before = beforeRefusal;
      if (before != null) {
        before.run();
      }
      throw new com.modcron.node.Overloaded(backedUp);
    }
    if (backedUpAfter != null && emitted.size() >= takeUntil) {
      throw new com.modcron.node.Overloaded(backedUpAfter);
    }
    emitted.add(new Object[] {output, message});
  }

  public HttpSource http() {
    return (method, path, handler) -> {
      listenMethod = method;
      listenPath = path;
      httpHandler = handler;
      return () -> registrationClosed = true;
    };
  }

  public ScheduleSource schedule() {
    return new ScheduleSource() {
      public Registration every(Duration interval, Consumer<ScheduledRun> t) {
        TestHost.this.every = interval;
        tick = t;
        return () -> registrationClosed = true;
      }

      /**
       * As the engine at a server start: a tick due at once (the last run one interval ago or
       * more) runs once at once, on a thread of its own as a server runs each tick.
       */
      public Registration every(
          Duration interval, java.time.Instant lastRun, Consumer<ScheduledRun> t) {
        Registration r = every(interval, t);
        TestHost.this.lastRun = lastRun;
        java.time.Instant now = now();
        if (lastRun != null && !lastRun.plus(interval).isAfter(now)) {
          ScheduledRun run = new ScheduledRun(lastRun.plus(interval), now);
          Thread.ofVirtual().name("test-tick").start(() -> t.accept(run));
        }
        return r;
      }

      public Registration cron(String expression, ZoneId zone, Consumer<ScheduledRun> t) {
        cronExpression = expression;
        cronZone = zone;
        tick = t;
        return () -> registrationClosed = true;
      }
    };
  }

  /** When true, {@code fail} records the cause instead of throwing. */
  boolean recordFailures;

  final List<Throwable> failures = new java.util.concurrent.CopyOnWriteArrayList<>();

  public void fail(Throwable cause) {
    if (recordFailures) {
      failures.add(cause);
      return;
    }
    throw new AssertionError(cause);
  }

  /** A pending reply that records its first answer. */
  static class Reply implements PendingReply {
    HttpReply answer;

    public boolean send(HttpReply r) {
      if (answer != null) return false;
      answer = r;
      return true;
    }

    public boolean isOpen() {
      return answer == null;
    }
  }

  /** A draft view with fixed answers. */
  static com.modcron.node.DraftView draft(boolean up, boolean down, Set<String> secrets) {
    return draft(up, down, secrets, List.of());
  }

  static com.modcron.node.DraftView draft(
      boolean up, boolean down, Set<String> secrets, List<JsonNode> others) {
    return new com.modcron.node.DraftView() {
      public List<JsonNode> otherConfigs(String t) {
        return others;
      }

      public boolean reachableDownstream(String t) {
        return down;
      }

      public boolean reachableUpstream(String t) {
        return up;
      }

      public boolean secretExists(String n) {
        return secrets.contains(n);
      }

      public boolean variableExists(String n) {
        return false;
      }

      public boolean outputWired(String o) {
        return true;
      }
    };
  }

  /** Every alarm text raised, in order. */
  final List<String> alarms = new java.util.concurrent.CopyOnWriteArrayList<>();

  /** How often the alarm was cleared. */
  final java.util.concurrent.atomic.AtomicInteger alarmsCleared =
      new java.util.concurrent.atomic.AtomicInteger();

  /** The alarm now raised, or null. */
  volatile String alarm;

  @Override
  public void alarm(String text) {
    if (text == null || text.isBlank()) {
      throw new IllegalArgumentException("An alarm needs a text");
    }
    alarms.add(text);
    alarm = text;
  }

  @Override
  public void clearAlarm() {
    alarmsCleared.incrementAndGet();
    alarm = null;
  }

  /** The access token of every service: a fake one (tests never hold a real token). */
  volatile String token = "host-token";

  /** The server says nobody has signed the service in. */
  volatile boolean signedOut;

  @Override
  public String accessToken(String serviceName) throws com.modcron.node.NodeError {
    if (signedOut) {
      throw new com.modcron.node.NeedsSigningIn(
          serviceName, "Service '" + serviceName + "' is not signed in: default/" + serviceName + " is not signed in.");
    }
    return token;
  }
}
