// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.NodeType;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A trigger whose messages carry content that someone outside the server wrote says so ({@code
 * takesOutsideInput}), so a node that is unsafe when a stranger chooses its input can warn; a
 * trigger that reads only the operator's own data does not.
 */
class OutsideInputMarksTest {
  @Test
  void triggersCarryingOutsideContentSayIt() {
    for (Class<?> c : List.<Class<?>>of(GmailIn.class))
      assertThat(c.getAnnotation(NodeType.class).takesOutsideInput())
          .as(c.getSimpleName())
          .isTrue();
  }

  @Test
  void triggersOfTheOperatorsOwnDataDoNot() {
    for (Class<?> c : List.<Class<?>>of(DriveIn.class, CalendarIn.class))
      assertThat(c.getAnnotation(NodeType.class).takesOutsideInput())
          .as(c.getSimpleName())
          .isFalse();
  }
}
