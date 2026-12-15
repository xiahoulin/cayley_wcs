package com.cayleywcs.auth;

/** Never include Redis keys, credentials or driver exception text in responses or logs. */
public final class SessionUnavailableException extends RuntimeException {
    public SessionUnavailableException() {
        super("认证存储暂不可用，请稍后重试");
    }
}
