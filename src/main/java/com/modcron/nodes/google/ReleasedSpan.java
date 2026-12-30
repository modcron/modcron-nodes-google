// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import java.time.Duration;

/**
 * How long a trigger goes on trying while its sign-in is refused.
 *
 * <p><b>The span and the 150 s line are the released versions' behaviour (when the engine
 * started it again), kept so that no update gives up sooner; they are not chosen values.</b> Those versions
 * failed the node at the fifth refusal; the engine started it again after 1 s, 30 s and 5 min, and
 * no more after the fourth failure in a row: four runs of four intervals, and 331 s. A run of 10
 * min or more made the engine forget the failures before it, so from 150 s on there was no end.
 *
 * <p>What is chosen is where the tries stand in the span: the first after one interval, so a stray
 * refusal costs no more than that, and the others evenly over the rest.
 */
final class ReleasedSpan {
  private static final Duration NO_END_FROM = Duration.ofSeconds(150);
  private static final Duration RESTARTS = Duration.ofSeconds(331);
  private static final int INTERVALS = 16;

  private ReleasedSpan() {}

  /** Whether a trigger with this interval gives up at all. */
  static boolean ends(Duration interval) {
    return interval.compareTo(NO_END_FROM) < 0;
  }

  /** From the first refusal on, no trigger with this interval gives up sooner. */
  static Duration of(Duration interval) {
    return interval.multipliedBy(INTERVALS).plus(RESTARTS);
  }

  /** The wait after the {@code refused}-th refusal, {@code elapsed} after the first. */
  static Duration waitAfter(int refused, Duration elapsed, Duration interval) {
    if (refused <= 1) {
      return interval;
    }
    if (refused < PollingTrigger.GIVE_UP_AFTER) {
      return of(interval).minus(interval).dividedBy(PollingTrigger.GIVE_UP_AFTER - 2);
    }
    Duration rest = of(interval).minus(elapsed);
    return rest.compareTo(interval) > 0 ? rest : interval;
  }

  /** An interval after the word "every": "15 minutes", "hour", "150 seconds". */
  static String words(Duration interval) {
    long s = Math.max(1, interval.toSeconds());
    long n = s % 3600 == 0 ? s / 3600 : s % 60 == 0 ? s / 60 : s;
    String unit = s % 3600 == 0 ? "hour" : s % 60 == 0 ? "minute" : "second";
    return n == 1 ? unit : n + " " + unit + "s";
  }
}
