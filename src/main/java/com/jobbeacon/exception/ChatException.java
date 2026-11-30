package com.jobbeacon.exception;

import com.jobbeacon.exception.base.BaseException;

public class ChatException extends BaseException {

  public static final String UNAVAILABLE = "chat_unavailable";
  public static final String DAILY_LIMIT = "chat_daily_limit";

  private static final int STATUS_CONFLICT = 409;
  private static final int STATUS_TOO_MANY_REQUESTS = 429;
  private static final int STATUS_SERVICE_UNAVAILABLE = 503;

  private ChatException(int status, Throwable cause) {
    this(UNAVAILABLE, status, cause);
  }

  private ChatException(String code, int status, Throwable cause) {
    super(code, code, status, null);
    if (cause != null) {
      initCause(cause);
    }
  }

  public static ChatException unavailable() {
    return new ChatException(STATUS_SERVICE_UNAVAILABLE, null);
  }

  public static ChatException unavailable(Throwable cause) {
    return new ChatException(STATUS_SERVICE_UNAVAILABLE, cause);
  }

  public static ChatException busy() {
    return new ChatException(STATUS_CONFLICT, null);
  }

  public static ChatException dailyLimit() {
    return new ChatException(DAILY_LIMIT, STATUS_TOO_MANY_REQUESTS, null);
  }
}
