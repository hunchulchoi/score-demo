package com.wishket.scoredemo.cafe24;

/** 웹훅 수신 경로 전용 예외 — OAuth 계열 코드와 섞이지 않게 분리한다. */
public class Cafe24WebhookException extends RuntimeException {
    private final String code;

    public Cafe24WebhookException(String code, String message) {
        super(code + ": " + message);
        this.code = code;
    }

    public String code() { return code; }
}
