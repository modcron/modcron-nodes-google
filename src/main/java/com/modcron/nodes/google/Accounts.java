// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.NeedsSigningIn;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;

/** Where the real nodes get their client: from the server's service of type google-account. */
final class Accounts {
  private Accounts() {}

  /**
   * The default {@link ClientSource}: a processing node's client waits between tries with {@code
   * host.sleep}, a trigger's with the wait its stop ends; never a plain sleep a stop cannot end.
   */
  static final ClientSource SERVER =
      new ClientSource() {
        @Override
        public GoogleClient client(NodeHost<?> host, String service) throws NodeError {
          return Accounts.client(
              host, service, null, millis -> host.sleep(java.time.Duration.ofMillis(millis)));
        }

        @Override
        public GoogleClient client(NodeHost<?> host, String service, GoogleClient.Sleeper wait)
            throws NodeError {
          return Accounts.client(host, service, null, wait);
        }

        @Override
        public GoogleClient client(
            NodeHost<?> host, String service, GoogleClient.Sleeper wait, TokenSource tokens)
            throws NodeError {
          if (service == null || service.isBlank()) {
            throw new BadSetting("No service is chosen: pick a Google account service");
          }
          return new GoogleClient(
              Http.of(host.httpClient()), tokens, null, 5, wait, java.time.Duration.ofSeconds(60));
        }
      };

  /** What a node says of a Google service nobody has signed in (yet, or any more). */
  static String notSignedIn(String service) {
    return "Google is not signed in yet: open the service '"
        + service
        + "' in Settings › Services and press Sign in.";
  }

  /** A client for the service, waiting between tries with {@code wait}; testBase for tests. */
  static GoogleClient client(
      NodeHost<?> host, String service, String testBase, GoogleClient.Sleeper wait)
      throws NodeError {
    if (service == null || service.isBlank()) {
      throw new BadSetting("No service is chosen: pick a Google account service");
    }
    // The server refreshes the token; the node never sees the refresh token.
    return new GoogleClient(
        Http.of(host.httpClient()),
        tokens(host, service),
        testBase,
        5,
        wait,
        java.time.Duration.ofSeconds(60));
  }

  /**
   * The access token of a service from the server. {@link NeedsSigningIn} passes as it is; any
   * other failure to get one may pass by itself and becomes a {@link TokenUnavailable}.
   */
  static TokenSource tokens(NodeHost<?> host, String service) {
    return () -> {
      try {
        return host.accessToken(service);
      } catch (NeedsSigningIn e) {
        throw new NeedsSigningIn(e.service(), notSignedIn(service)); // our words, not the server's ids
      } catch (NodeError e) {
        throw new TokenUnavailable(e); // may pass by itself
      }
    };
  }
}
