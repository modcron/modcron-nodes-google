// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.NodeError;

/**
 * No whole answer came from Google: no connection, a dropped one, a time limit passed, or an answer
 * that stopped part-way. Lets the pollers tell it by type from an answer that says no.
 */
final class NoAnswer extends NodeError {
  private static final long serialVersionUID = 1L;

  NoAnswer(String message, Throwable cause) {
    super(message, cause);
  }
}
