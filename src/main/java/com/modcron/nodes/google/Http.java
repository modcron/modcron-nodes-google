// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The one HTTP client of the plugin, made from the host's builder ({@code host.httpClient()}), so
 * it goes through the server's outbound proxy and trusts the certificates the server is given. Its
 * work (answers, body streams) runs on virtual threads, not on a
 * pool of platform threads that grows with the calls under way. It is a static of this plugin's
 * class, so there is one per plugin load, never a JDK-wide one: when the plugin is replaced, the
 * client, its selector thread and its executor go with the old class loader (PluginUnloadTest). A
 * server has one engine and so one proxy: the client is made from the first host's builder, so a
 * proxy the server could change without a restart would not be followed until the plugin reloads.
 */
final class Http {
  private Http() {}

  private static final ExecutorService EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

  private static HttpClient client; // guarded by Http.class

  /** The plugin's client, made from {@code fromHost} if there is none yet. */
  static synchronized HttpClient of(HttpClient.Builder fromHost) {
    if (client == null) {
      // no plugin class loader in the context of the selector thread it starts (it inherits its
      // creator's and would keep a replaced plugin's loader alive)
      Thread me = Thread.currentThread();
      ClassLoader before = me.getContextClassLoader();
      me.setContextClassLoader(ClassLoader.getPlatformClassLoader());
      try {
        client =
            fromHost
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(20))
                .executor(EXECUTOR)
                .build();
      } finally {
        me.setContextClassLoader(before);
      }
    }
    return client;
  }

  /** For tests: a client without a host (the JDK's defaults), and a way to start afresh. */
  static HttpClient plain() {
    return of(HttpClient.newBuilder());
  }

  static synchronized void reset() {
    if (client != null) {
      client.shutdownNow();
      client = null;
    }
  }
}
