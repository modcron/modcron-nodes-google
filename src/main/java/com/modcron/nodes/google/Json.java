// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * The one JSON mapper of this plugin. Every JSON a node parses from outside input goes through it,
 * so nothing nested deeper than {@link #MAX_NESTING_DEPTH} levels gets in (a payload
 * just under Jackson's own limit of 500 broke the message log's writer).
 */
final class Json {
  private Json() {}

  /** The deepest nesting an outside JSON may have. Core's Server API refuses the same. */
  static final int MAX_NESTING_DEPTH = 200;

  /** What a sender is told when its JSON is too deep. */
  static final String TOO_DEEP_TEXT = "nested deeper than " + MAX_NESTING_DEPTH + " levels";

  static final JsonMapper MAPPER =
      JsonMapper.builder(
              JsonFactory.builder()
                  .streamReadConstraints(
                      StreamReadConstraints.builder().maxNestingDepth(MAX_NESTING_DEPTH).build())
                  .build())
          .build();

  /** Whether the failure of a parse is the nesting limit (and not, say, a syntax error). */
  static boolean isTooDeep(Throwable e) {
    return e instanceof StreamConstraintsException
        && e.getMessage() != null
        && e.getMessage().contains("nesting depth");
  }
}
