// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.testing.ServerJvm;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;

/**
 * A limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest
 * server: Google nodes that put files on the message as attachments, each at once, in a real
 * engine with working memory sized as a server sizes it.
 *
 * <ul>
 *   <li>{@code drive}: Google Drive's download of a file of each size in {@code mib} (only the
 *       first is used; by default the 50 MB a download may be);
 *   <li>{@code gmail}: Gmail's attachments of a mail with one attachment of each size in {@code
 *       mib}, each given by Gmail as base64url text in a JSON answer (37 MiB decoded is just under
 *       the 50 MB answer).
 * </ul>
 *
 * The stand-in Google writes each answer a chunk at a time, never held whole (it shares the heap),
 * and holds the first file of each node until all have asked, so they are read at once.
 *
 * <p>Arguments: {@code <drive|gmail> <nodes, comma-separated> <expect: file|words|words:<what they
 * say>|either> [mib, comma-separated]}. Prints what arrived; exits 0 when every node ended in the
 * whole of its files or a refusal in words, as expected; 1 otherwise. Running out of memory ends
 * the JVM.
 */
public final class DownloadsAtTheLimit {
  private DownloadsAtTheLimit() {}

  static volatile String base;

  /** Google Drive on the stand-in Google. */
  @NodeType(id = "google-limit-drive", name = "Drive", category = "general")
  public static class LimitDrive extends Drive {
    public LimitDrive() {
      super(DownloadsAtTheLimit::client);
    }
  }

  /** Gmail on the stand-in Google. */
  @NodeType(id = "google-limit-gmail", name = "Gmail", category = "general")
  public static class LimitGmail extends Gmail {
    public LimitGmail() {
      super(DownloadsAtTheLimit::client);
    }
  }

  static GoogleClient client(NodeHost<?> host, String service) throws NodeError {
    return Accounts.client(host, service, base, ms -> host.sleep(Duration.ofMillis(ms)));
  }

  /** Sends one message at start. */
  @NodeType(id = "google-limit-once", name = "Once", category = "triggers")
  public static class Once implements TriggerNode<Once.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual()
          .start(() -> host.emit("out", host.newMessage(host.json().objectNode().put("go", 1))));
    }
  }

  /** Puts an error's words in the payload, for the sink. */
  @NodeType(id = "google-limit-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      String what = in.error() == null ? "(no error)" : in.error().what();
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("refused", what)));
    }
  }

  static void json(HttpExchange ex, String body) throws IOException {
    byte[] b = body.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, b.length);
    ex.getResponseBody().write(b);
    ex.close();
  }

  /** Gmail's answer for an attachment of {@code size} zero bytes, written as it goes. */
  static void base64Answer(HttpExchange ex, long size) throws IOException {
    byte[] head = ("{\"size\":" + size + ",\"data\":\"").getBytes(StandardCharsets.US_ASCII);
    byte[] tail = "\"}".getBytes(StandardCharsets.US_ASCII);
    long groups = size / 3;
    int rest = (int) (size % 3);
    long text = groups * 4 + (rest == 0 ? 0 : 4);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, head.length + text + tail.length);
    byte[] chunk = "AAAA".repeat(16 * 1024).getBytes(StandardCharsets.US_ASCII);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(head);
      for (long sent = 0; sent < groups * 4; sent += chunk.length) {
        out.write(chunk, 0, (int) Math.min(chunk.length, groups * 4 - sent));
      }
      if (rest == 1) {
        out.write("AA==".getBytes(StandardCharsets.US_ASCII));
      } else if (rest == 2) {
        out.write("AAA=".getBytes(StandardCharsets.US_ASCII));
      }
      out.write(tail);
    }
  }

  public static void main(String[] args) throws Exception {
    ServerJvm.requireImageCollector();
    boolean gmail = args[0].equals("gmail");
    List<String> nodes = List.of(args[1].split(","));
    String expect = args[2];
    List<Long> sizes = new ArrayList<>();
    for (String m : (args.length > 3 ? args[3] : gmail ? "37" : "50").split(",")) {
      sizes.add(Long.parseLong(m) << 20);
    }
    if (!gmail) {
      sizes = List.of(sizes.getFirst());
    }
    long whole = sizes.stream().mapToLong(Long::longValue).sum();
    System.out.println(
        "Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB; " + nodes.size() + " x "
            + args[0] + " of " + sizes + " bytes");
    List<Long> files = sizes;
    CountDownLatch all = new CountDownLatch(nodes.size());
    HttpServer google = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    google.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    google.createContext(
        "/",
        ex -> {
          ex.getRequestBody().readAllBytes();
          String path = ex.getRequestURI().getPath();
          String query = ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery();
          if (!"Bearer demo-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
            ex.sendResponseHeaders(401, -1);
            ex.close();
            return;
          }
          if (path.startsWith("/drive/v3/files/") && !query.contains("alt=media")) {
            String id = path.substring(path.lastIndexOf('/') + 1);
            json(ex, "{\"id\":\"" + id + "\",\"name\":\"" + id + ".bin\","
                + "\"mimeType\":\"application/octet-stream\"}");
            return;
          }
          if (path.startsWith("/gmail/v1/users/me/messages/") && !path.contains("/attachments/")) {
            StringBuilder parts = new StringBuilder();
            for (int i = 0; i < files.size(); i++) {
              parts.append(i == 0 ? "" : ",")
                  .append("{\"partId\":\"").append(i + 1).append("\",\"filename\":\"file-")
                  .append(i).append(".bin\",\"mimeType\":\"application/octet-stream\",")
                  .append("\"body\":{\"attachmentId\":\"att-").append(i).append("\",\"size\":")
                  .append(files.get(i)).append("}}");
            }
            json(ex, "{\"id\":\"m1\",\"threadId\":\"t1\",\"labelIds\":[\"INBOX\"],"
                + "\"payload\":{\"mimeType\":\"multipart/mixed\",\"headers\":[],\"parts\":["
                + parts + "]}}");
            return;
          }
          int file = 0;
          if (path.contains("/attachments/att-")) {
            file = Integer.parseInt(path.substring(path.lastIndexOf('-') + 1));
          }
          if (file == 0) {
            // the first file of each node: every node reads at once
            all.countDown();
            try {
              all.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          if (gmail) {
            base64Answer(ex, files.get(file));
            return;
          }
          long length = files.getFirst();
          ex.getResponseHeaders().add("Content-Type", "application/octet-stream");
          ex.sendResponseHeaders(200, length);
          byte[] chunk = new byte[64 * 1024];
          try (OutputStream out = ex.getResponseBody()) {
            for (long sent = 0; sent < length; sent += chunk.length) {
              out.write(chunk, 0, (int) Math.min(chunk.length, length - sent));
            }
          }
        });
    google.start();
    base = "http://127.0.0.1:" + google.getAddress().getPort();
    boolean ok;
    try (SmallServer server =
        SmallServer.start(
            LimitDrive.class, LimitGmail.class, GoogleAccount.class, Once.class, Words.class)) {
      System.out.println("Working memory: " + (server.workBytes() >> 20) + " MB");
      server.service("google", new GoogleAccount("client-id", "client-secret", List.of()));
      server.accessToken("google", "demo-token");
      server.node("words", "google-limit-words", Map.of());
      server.toSink("words", "out");
      for (String n : nodes) {
        server.node(
            n,
            gmail ? "google-limit-gmail" : "google-limit-drive",
            gmail
                ? Map.of("service", "google", "operation", "attachments", "messageId", "m-" + n)
                : Map.of("service", "google", "operation", "download", "fileId", "file-" + n));
        server.node("once-" + n, "google-limit-once", Map.of());
        server.wire("once-" + n, "out", n).toSink(n, "out");
        server.wire(n, "error", "words");
      }
      server.deploy();
      boolean arrived = server.awaitArrived(nodes.size(), Duration.ofSeconds(180));
      int results = 0;
      int words = 0;
      for (SmallServer.Arrived a : server.arrived()) {
        JsonNode p = a.payload();
        if (p.has("refused")) {
          System.out.println("Refused in words: " + p.path("refused").asString());
          words++;
        } else {
          long size = a.attachments().values().stream().mapToLong(Long::longValue).sum();
          System.out.println("A result: attachments " + a.attachments());
          if (size == whole && a.attachments().size() == sizes.size()) {
            results++;
          } else {
            System.out.println("... not the whole of what was sent (" + whole + " bytes)");
          }
        }
      }
      ok = arrived && results + words == nodes.size();
      if (expect.equals("file")) {
        ok &= results == nodes.size();
      } else if (expect.startsWith("words")) {
        ok &= words == nodes.size();
        String must = expect.startsWith("words:") ? expect.substring(6) : "";
        for (SmallServer.Arrived a : server.arrived()) {
          ok &= a.payload().path("refused").asString("").contains(must);
        }
      }
      System.out.println(
          (ok ? "OK" : "NOT OK") + ": " + results + " whole, " + words + " in words, of "
              + nodes.size() + (arrived ? "" : " (not all arrived in time)"));
    } finally {
      google.stop(0);
    }
    System.exit(ok ? 0 : 1);
  }
}
