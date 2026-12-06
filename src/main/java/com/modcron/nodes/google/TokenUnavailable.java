// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.NodeError;

/**
 * The server could not give an access token for a reason that may pass by itself, such as Google's
 * token address not answering a refresh: a plain {@link NodeError} from {@code host.accessToken},
 * as opposed to {@link com.modcron.node.NeedsSigningIn}. Lets the pollers tell the two apart by
 * type.
 */
final class TokenUnavailable extends NodeError {
  private static final long serialVersionUID = 1L;

  TokenUnavailable(NodeError cause) {
    super(cause.getMessage(), cause);
  }
}
