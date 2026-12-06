// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.NodeError;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A time a user typed: an ISO date or date-time, or "now", "now+30m", "now-2d" (units m, h, d, w),
 * "today" or "tomorrow".
 */
final class TimeSpec {
  /**
   * A resolved time: a whole day (date), or a moment (dateTime, in RFC 3339 when it has an offset).
   */
  record Value(boolean allDay, String text, boolean hasOffset) {
    /** RFC 3339 for a range limit, with a date taken as the start of that day in the zone. */
    String asInstant(ZoneId zone) {
      if (allDay) {
        return LocalDate.parse(text).atStartOfDay(zone).toInstant().toString();
      }
      if (hasOffset) {
        return text;
      }
      return LocalDateTime.parse(text).atZone(zone).toInstant().toString();
    }

    Instant instant(ZoneId zone) {
      return Instant.parse(asInstant(zone));
    }
  }

  private static final Pattern RELATIVE = Pattern.compile("now(?:([+-])(\\d+)([mhdw]))?");
  private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

  private TimeSpec() {}

  static Value parse(String text, Instant now, ZoneId zone, String what) throws NodeError {
    String t = text == null ? "" : text.strip();
    if (t.isEmpty()) {
      throw new NodeError("'" + what + "' is empty");
    }
    Matcher m = RELATIVE.matcher(t);
    if (m.matches()) {
      Instant at = now;
      if (m.group(1) != null) {
        long n = Long.parseLong(m.group(2)) * (m.group(1).equals("-") ? -1 : 1);
        Duration d =
            switch (m.group(3)) {
              case "m" -> Duration.ofMinutes(n);
              case "h" -> Duration.ofHours(n);
              case "d" -> Duration.ofDays(n);
              default -> Duration.ofDays(7 * n);
            };
        at = at.plus(d);
      }
      return new Value(false, at.toString(), true);
    }
    if (t.equals("today") || t.equals("tomorrow")) {
      LocalDate d = LocalDate.ofInstant(now, zone);
      return new Value(true, (t.equals("today") ? d : d.plusDays(1)).toString(), false);
    }
    if (DATE.matcher(t).matches()) {
      try {
        LocalDate.parse(t);
      } catch (DateTimeParseException e) {
        throw new NodeError("'" + what + "' is not a valid date: " + t, e);
      }
      return new Value(true, t, false);
    }
    try {
      OffsetDateTime.parse(t);
      return new Value(false, t, true);
    } catch (DateTimeParseException ignored) {
      // maybe local
    }
    try {
      return new Value(
          false,
          java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(LocalDateTime.parse(t)),
          false);
    } catch (DateTimeParseException e) {
      throw new NodeError(
          "'"
              + what
              + "' is not a time I understand: "
              + t
              + " (use 2026-12-03, 2026-12-03T10:00:00+01:00, now, now+2h or today)",
          e);
    }
  }

  static ZoneId zone(String id) throws NodeError {
    if (id == null || id.isBlank()) {
      return ZoneOffset.UTC;
    }
    try {
      return ZoneId.of(id.strip());
    } catch (RuntimeException e) {
      throw new NodeError("Unknown time zone '" + id + "'", e);
    }
  }
}
