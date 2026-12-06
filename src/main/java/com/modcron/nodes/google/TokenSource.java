// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.NodeError;

/**
 * Gives the current OAuth access token of one Google account service. The server refreshes it; a
 * node never sees the refresh token.
 */
public interface TokenSource {

  /** A token that is valid now. */
  String accessToken() throws NodeError;

  /** Called after Google answered 401, so the next call asks for a fresh token. */
  default void invalidate() {}
}
