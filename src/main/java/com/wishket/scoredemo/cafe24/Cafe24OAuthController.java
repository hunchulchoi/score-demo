package com.wishket.scoredemo.cafe24;

import java.net.URI;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * M4-1 카페24 OAuth 엔드포인트.
 * - /api/admin/cafe24/** 는 SecurityConfig에서 OPERATOR 전용
 * - /oauth/cafe24/callback 은 카페24 리다이렉트가 도착하는 공개 경로 —
 *   인증 대신 단회용 state로 CSRF를 방어한다
 */
@RestController
public class Cafe24OAuthController {

    private final Cafe24OAuthService oauth;

    public Cafe24OAuthController(Cafe24OAuthService oauth) {
        this.oauth = oauth;
    }

    /** 운영자가 브라우저로 열면 카페24 동의 화면으로 보낸다. */
    @GetMapping("/api/admin/cafe24/install")
    public ResponseEntity<Void> install() {
        var req = oauth.authorizeRequest();
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(req.url())).build();
    }

    /** 카페24 → 여기로 리다이렉트. 성공/실패를 HTML로만 보여주고 토큰은
     *  절대 응답·로그에 싣지 않는다. */
    @GetMapping(value = "/oauth/cafe24/callback",
            produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> callback(@RequestParam(required = false) String code,
                                           @RequestParam(required = false) String state,
                                           @RequestParam(required = false) String error) {
        if (error != null) {
            return html(HttpStatus.BAD_REQUEST,
                    "카페24 동의 거부/오류: " + esc(error));
        }
        try {
            oauth.handleCallback(code, state);
            return html(HttpStatus.OK,
                    "카페24 연동 완료 — 이 창을 닫고 운영자 화면으로 돌아가세요.");
        } catch (Cafe24OAuthException e) {
            HttpStatus st = "BAD_STATE".equals(e.code())
                    || "MISSING_CODE".equals(e.code())
                    ? HttpStatus.BAD_REQUEST : HttpStatus.BAD_GATEWAY;
            return html(st, "연동 실패 (" + e.code() + ")");
        }
    }

    @GetMapping("/api/admin/cafe24/status")
    public Map<String, Object> status() {
        return oauth.status();
    }

    @PostMapping("/api/admin/cafe24/refresh")
    public Map<String, Object> refresh() {
        return oauth.refresh();
    }

    /** 살아있는 access token으로 admin/mall을 호출 — 401이면 갱신 후 1회 재시도. */
    @GetMapping("/api/admin/cafe24/verify")
    public Map<String, Object> verify() {
        return oauth.verifyMallApi();
    }

    /** 분류된 실패를 JSON으로 — 업스트림 원문·내부 메시지는 응답에 싣지 않는다. */
    @org.springframework.web.bind.annotation.ExceptionHandler(Cafe24OAuthException.class)
    public ResponseEntity<Map<String, Object>> onError(Cafe24OAuthException e) {
        HttpStatus st = switch (e.code()) {
            case "BAD_STATE", "MISSING_CODE", "NOT_CONFIGURED",
                 "INVALID_MALL_ID", "HTTPS_REQUIRED", "NOT_CONNECTED" ->
                    HttpStatus.BAD_REQUEST;
            case "REAUTH_REQUIRED" -> HttpStatus.CONFLICT;
            default -> HttpStatus.BAD_GATEWAY;
        };
        return ResponseEntity.status(st).body(Map.of("code", e.code()));
    }

    private static ResponseEntity<String> html(HttpStatus st, String msg) {
        return ResponseEntity.status(st).contentType(MediaType.TEXT_HTML)
                .body("<!doctype html><meta charset=utf-8><body style="
                        + "\"font-family:sans-serif;padding:2em\">" + msg
                        + "</body>");
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;");
    }
}
