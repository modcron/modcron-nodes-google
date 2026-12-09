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

  /**
   * Called after Google refused the token, before the call is tried once more (see {@link
   * GoogleClient}): the next {@link #accessToken} should be a current one, not one kept for the
   * poll (see {@link PollingTrigger}). A node's source asks the server on every call anyway, so for
   * it this does nothing: the one more try is signed with the server's current token, which is a
   * new one only if the server renewed it meanwhile.
   */
  default void invalidate() {}

  /**
   * Whether a 403 (other than a rate limit) may be fixed by a current token, so the call is worth
   * one more try after {@link #invalidate}. False for a node: a 403 means the account lacks a right
   * or a scope, which no token renewal gives it, so the call (a send included) is not repeated.
   * True for a trigger's poll token, which signs a whole poll with the token its account was
   * checked with: the server's current token may be another account's, which the trigger must find
   * out ({@link PollingTrigger}).
   */
  default boolean mayRenewForAccessDenied() {
    return false;
  }
}
