package com.wishket.scoredemo.cafe24;

/** 카페24 OAuth 흐름의 분류된 실패. code는 응답 본문/로그용 안전한 식별자다. */
public class Cafe24OAuthException extends RuntimeException {

    private final String code;

    public Cafe24OAuthException(String code, String message) {
        super(code + ": " + message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
