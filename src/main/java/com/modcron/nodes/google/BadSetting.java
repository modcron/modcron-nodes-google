// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.NodeError;

/** A setting of the node cannot be used as it is: an operator must change it, or what it names. */
final class BadSetting extends NodeError {
  private static final long serialVersionUID = 1L;

  BadSetting(String message) {
    super(message);
  }
}
