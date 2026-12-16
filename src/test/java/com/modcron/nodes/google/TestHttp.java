// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import java.net.http.HttpClient;
import java.time.Duration;

/** What the tests use: a client without a host (the JDK's defaults); the plugin's own code always gets the host's. */
final class TestHttp {

  private TestHttp() {}

  static HttpClient plain() {
    return Http.of(HttpClient.newBuilder());
  }

  /** A Google client over {@link #plain()}, with the 60 s call time limit. */
  static GoogleClient google(
      TokenSource tokens, String testBase, int retries, GoogleClient.Sleeper sleeper) {
    return google(tokens, testBase, retries, sleeper, Duration.ofSeconds(60));
  }

  static GoogleClient google(
      TokenSource tokens,
      String testBase,
      int retries,
      GoogleClient.Sleeper sleeper,
      Duration timeout) {
    return new GoogleClient(plain(), tokens, testBase, retries, sleeper, timeout);
  }
}
