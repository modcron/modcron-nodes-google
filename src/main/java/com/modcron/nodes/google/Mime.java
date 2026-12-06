// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Builds an RFC 5322 mail with a text or HTML body and attachments. */
final class Mime {
  private Mime() {}

  record Attached(String name, String contentType, byte[] data) {}

  static String build(
      Map<String, String> headers, String body, boolean html, List<Attached> attachments) {
    StringBuilder s = new StringBuilder();
    Map<String, String> h = new LinkedHashMap<>(headers);
    for (var e : h.entrySet()) {
      if (e.getValue() != null && !e.getValue().isBlank()) {
        s.append(e.getKey())
            .append(": ")
            .append(headerValue(e.getKey(), e.getValue()))
            .append("\r\n");
      }
    }
    s.append("MIME-Version: 1.0\r\n");
    String type = html ? "text/html" : "text/plain";
    if (attachments.isEmpty()) {
      s.append(textPart(type, body));
      return s.toString();
    }
    String boundary = "modcron-" + UUID.randomUUID();
    s.append("Content-Type: multipart/mixed; boundary=\"").append(boundary).append("\"\r\n\r\n");
    s.append("--").append(boundary).append("\r\n").append(textPart(type, body)).append("\r\n");
    for (Attached a : attachments) {
      String name = clean(a.name());
      String ct =
          a.contentType() == null || a.contentType().isBlank()
              ? "application/octet-stream"
              : clean(a.contentType());
      s.append("--").append(boundary).append("\r\n");
      s.append("Content-Type: ")
          .append(ct)
          .append("; name=\"")
          .append(ascii(name))
          .append("\"\r\n");
      s.append("Content-Disposition: attachment; filename=\"").append(ascii(name)).append("\"");
      if (!isAscii(name)) {
        s.append("; filename*=UTF-8''").append(Support.enc(name));
      }
      s.append("\r\nContent-Transfer-Encoding: base64\r\n\r\n");
      s.append(wrap(Base64.getEncoder().encodeToString(a.data()))).append("\r\n");
    }
    s.append("--").append(boundary).append("--\r\n");
    return s.toString();
  }

  private static String textPart(String type, String body) {
    return "Content-Type: "
        + type
        + "; charset=UTF-8\r\nContent-Transfer-Encoding: base64\r\n\r\n"
        + wrap(Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8)))
        + "\r\n";
  }

  /** A header value without line breaks (so a field cannot inject headers), encoded if needed. */
  static String headerValue(String name, String value) {
    String v = clean(value);
    if (isAscii(v)) {
      return v;
    }
    if (name.equalsIgnoreCase("Subject")) {
      return encodedWords(v);
    }
    // Addresses: encode a display name only.
    List<String> parts = new ArrayList<>();
    for (String a : splitAddresses(v)) {
      int lt = a.lastIndexOf('<');
      if (lt > 0 && !isAscii(a.substring(0, lt))) {
        String display = a.substring(0, lt).strip().replaceAll("^\"|\"$", "");
        parts.add(encodedWords(display) + " " + a.substring(lt));
      } else {
        parts.add(a);
      }
    }
    return String.join(", ", parts);
  }

  static String encodedWords(String v) {
    List<String> words = new ArrayList<>();
    StringBuilder chunk = new StringBuilder();
    int bytes = 0;
    for (int i = 0; i < v.length(); ) {
      int cp = v.codePointAt(i);
      String c = new String(Character.toChars(cp));
      int n = c.getBytes(StandardCharsets.UTF_8).length;
      if (bytes + n > 36) {
        words.add(word(chunk.toString()));
        chunk.setLength(0);
        bytes = 0;
      }
      chunk.append(c);
      bytes += n;
      i += Character.charCount(cp);
    }
    if (!chunk.isEmpty()) {
      words.add(word(chunk.toString()));
    }
    return String.join("\r\n ", words);
  }

  private static String word(String s) {
    return "=?UTF-8?B?"
        + Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8))
        + "?=";
  }

  static String clean(String s) {
    return s.replace("\r", " ").replace("\n", " ").strip();
  }

  static boolean isAscii(String s) {
    return s.chars().allMatch(c -> c < 128);
  }

  private static String ascii(String s) {
    StringBuilder b = new StringBuilder();
    for (char c : s.toCharArray()) {
      b.append(c < 128 && c != '"' && c != '\\' ? c : '_');
    }
    return b.toString();
  }

  private static String wrap(String b64) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < b64.length(); i += 76) {
      if (i > 0) {
        b.append("\r\n");
      }
      b.append(b64, i, Math.min(b64.length(), i + 76));
    }
    return b.toString();
  }

  /** Splits "A <a@x>, b@y" at commas outside quotes and angle brackets. */
  static List<String> splitAddresses(String list) {
    List<String> out = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    boolean quoted = false;
    int angle = 0;
    for (char c : list.toCharArray()) {
      if (c == '"') {
        quoted = !quoted;
      } else if (!quoted && c == '<') {
        angle++;
      } else if (!quoted && c == '>') {
        angle = Math.max(0, angle - 1);
      }
      if (c == ',' && !quoted && angle == 0) {
        addIfAny(out, cur);
      } else {
        cur.append(c);
      }
    }
    addIfAny(out, cur);
    return out;
  }

  private static void addIfAny(List<String> out, StringBuilder cur) {
    if (!cur.toString().isBlank()) {
      out.add(cur.toString().strip());
    }
    cur.setLength(0);
  }

  /** The bare address of "Name <a@x>" or "a@x", lower case. */
  static String address(String one) {
    int lt = one.lastIndexOf('<');
    int gt = one.lastIndexOf('>');
    String a = lt >= 0 && gt > lt ? one.substring(lt + 1, gt) : one;
    return a.strip().toLowerCase();
  }
}
