// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;

/** Gives a node the client for the Google account service named in its config. */
@FunctionalInterface
public interface ClientSource {
  /**
   * The client of a processing node, used inside {@code onMessage}: it waits between tries with
   * {@code host.sleep}, which is not running time and which the engine ends on a reset, deploy or
   * stop.
   */
  GoogleClient client(NodeHost<?> host, String service) throws NodeError;

  /**
   * The client of a trigger, which has no {@code host.sleep}: it waits between tries with {@code
   * wait}, which the trigger's stop ends. A source that brings its own wait (tests) keeps it.
   */
  default GoogleClient client(NodeHost<?> host, String service, GoogleClient.Sleeper wait)
      throws NodeError {
    return client(host, service);
  }

  /** Where the service's current access token comes from (a trigger reads it once per poll). */
  default TokenSource tokens(NodeHost<?> host, String service) {
    return Accounts.tokens(host, service);
  }

  /**
   * A trigger's client that signs every call with {@code tokens} (the token of the poll under way),
   * waiting between tries with {@code wait}. A source that triggers use must implement it: the
   * default refuses, so no trigger signs with a token its account check has not seen.
   */
  default GoogleClient client(
      NodeHost<?> host, String service, GoogleClient.Sleeper wait, TokenSource tokens)
      throws NodeError {
    throw new UnsupportedOperationException(
        "This client source cannot sign with a given token, which a trigger needs");
  }
}
