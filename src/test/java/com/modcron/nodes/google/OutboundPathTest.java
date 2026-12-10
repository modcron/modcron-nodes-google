// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The plugin's calls leave by the server's outbound path: through its proxy and trusting the
 * certificates it is given, as the host's HTTP client builder sets them.
 */
class OutboundPathTest {
  @BeforeEach
  void fresh() {
    Http.reset(); // the client is made from the first host's builder: start afresh for this one
  }

  @AfterEach
  void restore() {
    Http.reset();
  }

  private tools.jackson.databind.JsonNode get(TestHost<?> host, String base) throws Exception {
    return Accounts.client(host, "acc", base, ms -> {}).json(Req.get("https://www.googleapis.com/x/me"));
  }

  @Test
  void aCallGoesThroughTheServersProxy() throws Exception {
    List<String> seen = new CopyOnWriteArrayList<>();
    HttpServer proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    proxy.createContext(
        "/",
        ex -> {
          seen.add(ex.getRequestMethod() + " " + ex.getRequestURI());
          ex.getRequestBody().readAllBytes();
          byte[] body = "{\"id\":\"via-proxy\"}".getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().add("Content-Type", "application/json");
          ex.sendResponseHeaders(200, body.length);
          ex.getResponseBody().write(body);
          ex.close();
        });
    proxy.start();
    try {
      var host = new TestHost<>(GoogleApiRequestTest.get("https://www.googleapis.com/x", null));
      host.proxy = ProxySelector.of(new InetSocketAddress("127.0.0.1", proxy.getAddress().getPort()));
      // a name nothing resolves: only the proxy can answer
      assertThat(get(host, "http://graph.invalid").toString()).contains("via-proxy");
      assertThat(seen).singleElement().asString().contains("graph.invalid").contains("/x/me");
    } finally {
      proxy.stop(0);
    }
  }

  @Test
  void aServerWithACertificateTheServerWasGivenIsTrusted() throws Exception {
    Path dir = Files.createTempDirectory("outbound");
    Path p12 = dir.resolve("k.p12");
    Process keytool =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "s", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=localhost", "-ext", "san=dns:localhost,ip:127.0.0.1", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", p12.toString(),
                "-storepass", "changeit", "-keypass", "changeit")
            .redirectErrorStream(true)
            .start();
    keytool.getInputStream().readAllBytes();
    assertThat(keytool.waitFor()).isZero();
    KeyStore store = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(p12)) {
      store.load(in, "changeit".toCharArray());
    }
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(store, "changeit".toCharArray());
    SSLContext serverSide = SSLContext.getInstance("TLS");
    serverSide.init(keys.getKeyManagers(), null, null);
    TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trust.init(store); // the extra certificate: this one authority only
    SSLContext clientSide = SSLContext.getInstance("TLS");
    clientSide.init(null, trust.getTrustManagers(), null);

    HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(serverSide));
    server.createContext(
        "/",
        ex -> {
          ex.getRequestBody().readAllBytes();
          byte[] body = "{\"id\":\"tls-ok\"}".getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().add("Content-Type", "application/json");
          ex.sendResponseHeaders(200, body.length);
          ex.getResponseBody().write(body);
          ex.close();
        });
    server.start();
    try {
      var host = new TestHost<>(GoogleApiRequestTest.get("https://www.googleapis.com/x", null));
      host.trusted = clientSide;
      assertThat(get(host, "https://localhost:" + server.getAddress().getPort()).toString()).contains("tls-ok");
    } finally {
      server.stop(0);
    }
  }

  @Test
  void theServersOwnWordsForARefusedCertificateReachTheError() {
    var failure =
        new java.io.IOException(
            "The certificate of graph.example is not one this server trusts. Put its authority's certificate in modcron.tls.extra-certificates and restart.",
            new javax.net.ssl.SSLHandshakeException("PKIX path building failed"));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> new GoogleClient(new Failing(failure), () -> "tok", null, 0, ms -> {}, java.time.Duration.ofSeconds(5)).json(Req.get("https://www.googleapis.com/x/me")))
        .isInstanceOf(com.modcron.node.NodeError.class)
        .hasMessageContaining("The certificate of graph.example is not one this server trusts. Put its authority's certificate in modcron.tls.extra-certificates and restart.");
  }

  /** A client whose every call fails as the engine's does: an IOException in its own words. */
  static final class Failing extends java.net.http.HttpClient {
    private final java.io.IOException failure;

    Failing(java.io.IOException failure) {
      this.failure = failure;
    }

    @Override public java.util.Optional<java.net.CookieHandler> cookieHandler() { return java.util.Optional.empty(); }
    @Override public java.util.Optional<java.time.Duration> connectTimeout() { return java.util.Optional.empty(); }
    @Override public Redirect followRedirects() { return Redirect.NEVER; }
    @Override public java.util.Optional<ProxySelector> proxy() { return java.util.Optional.empty(); }
    @Override public SSLContext sslContext() { return null; }
    @Override public javax.net.ssl.SSLParameters sslParameters() { return new javax.net.ssl.SSLParameters(); }
    @Override public java.util.Optional<java.net.Authenticator> authenticator() { return java.util.Optional.empty(); }
    @Override public Version version() { return Version.HTTP_1_1; }
    @Override public java.util.Optional<java.util.concurrent.Executor> executor() { return java.util.Optional.empty(); }

    @Override
    public <T> java.net.http.HttpResponse<T> send(
        java.net.http.HttpRequest r, java.net.http.HttpResponse.BodyHandler<T> h) throws java.io.IOException {
      throw failure;
    }

    @Override
    public <T> java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<T>> sendAsync(
        java.net.http.HttpRequest r, java.net.http.HttpResponse.BodyHandler<T> h) {
      return java.util.concurrent.CompletableFuture.failedFuture(failure);
    }

    @Override
    public <T> java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<T>> sendAsync(
        java.net.http.HttpRequest r,
        java.net.http.HttpResponse.BodyHandler<T> h,
        java.net.http.HttpResponse.PushPromiseHandler<T> p) {
      return sendAsync(r, h);
    }
  }
}
