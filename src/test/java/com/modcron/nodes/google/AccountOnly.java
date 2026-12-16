// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

/**
 * For test pollers that do not call Google: a client source whose token never changes. Their {@code
 * readAccount} answers without a call.
 */
final class AccountOnly {
  private AccountOnly() {}

  static ClientSource source() {
    return new ClientSource() {
      @Override
      public GoogleClient client(com.modcron.node.NodeHost<?> host, String service) {
        return TestHttp.google(() -> "t", "http://127.0.0.1:9", 0, ms -> {});
      }

      @Override
      public GoogleClient client(
          com.modcron.node.NodeHost<?> host,
          String service,
          GoogleClient.Sleeper wait,
          TokenSource tokens) {
        return TestHttp.google(tokens, "http://127.0.0.1:9", 0, ms -> {});
      }

      @Override
      public TokenSource tokens(com.modcron.node.NodeHost<?> host, String service) {
        return () -> "t";
      }
    };
  }
}
