// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.testing.NodeHarness;
import java.util.List;

/**
 * Tells the engine's alarm for a crashed trigger from one the plugin raised. Some Modcron versions
 * raise their own alarm from a crash until the trigger emits or has run for a while; others raise
 * none. The engine's text starts with one of {@link #ENGINE_PREFIXES}; any other alarm is the
 * plugin's.
 */
final class CrashAlarm {
  private static final List<String> ENGINE_PREFIXES =
      List.of("Stopped by a crash", "Started again after", "Hard failed after");

  private CrashAlarm() {}

  /** The text of the alarm the plugin raised, or null: no alarm, or the engine's own. */
  static String raisedByPlugin(NodeHarness h) {
    var alarm = h.alarm();
    if (alarm == null || ENGINE_PREFIXES.stream().anyMatch(alarm.text()::startsWith)) {
      return null;
    }
    return alarm.text();
  }
}
