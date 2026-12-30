// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.NodeError;
import java.time.Duration;

/** An error answer from a Google API: its code, status and message, as Google gave them. */
public class GoogleException extends NodeError {
  private final int code;
  private final String status;
  private final String reason;
  private final String googleMessage;
  private final Duration retryAfter;

  public GoogleException(int code, String status, String reason, String googleMessage) {
    this(code, status, reason, googleMessage, describe(code, status, googleMessage), null);
  }

  private GoogleException(
      int code,
      String status,
      String reason,
      String googleMessage,
      String message,
      Duration retryAfter) {
    super(message);
    this.code = code;
    this.status = status;
    this.reason = reason;
    this.googleMessage = googleMessage;
    this.retryAfter = retryAfter;
  }

  /** The same error, with how long Google asked to wait (null: it did not say). */
  GoogleException withRetryAfter(Duration wait) {
    return new GoogleException(code, status, reason, googleMessage, getMessage(), wait);
  }

  /** The same error, saying that the call may or may not have been carried out. */
  GoogleException mayHaveBeenCarriedOut() {
    return new GoogleException(
        code, status, reason, googleMessage, getMessage() + GoogleClient.MAYBE, retryAfter);
  }

  static String describe(int code, String status, String message) {
    StringBuilder s = new StringBuilder("Google error ").append(code);
    if (status != null && !status.isBlank()) {
      s.append(" ").append(status);
    }
    if (message != null && !message.isBlank()) {
      s.append(": ").append(message);
    }
    return s.toString();
  }

  /** The HTTP status code, as in {@code error.code}. */
  public int code() {
    return code;
  }

  /** Google's status word such as NOT_FOUND, or null. */
  public String status() {
    return status;
  }

  /** The first reason in {@code error.errors}, such as rateLimitExceeded, or null. */
  public String reason() {
    return reason;
  }

  /** How long Google asked to wait before the next call, or null. */
  Duration retryAfter() {
    return retryAfter;
  }

  public String googleMessage() {
    return googleMessage;
  }
}
