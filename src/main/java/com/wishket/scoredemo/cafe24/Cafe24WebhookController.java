package com.wishket.scoredemo.cafe24;

import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 카페24 실시간 웹훅 수신 (M4-3).
 *
 * <p>POST /api/cafe24/webhook/{token} — 카페24가 직접 호출하는 공개 경로.
 * 카페24는 서명을 보내지 않으므로, 개발자센터에 등록하는 URL의 시크릿
 * 토큰({@code CAFE24_WEBHOOK_SECRET})으로 출처를 증명한다. 토큰이 틀리면
 * 404 — 엔드포인트 존재 여부도 숨긴다. 시크릿 미설정(로컬 개발)이면 어떤
 * 토큰도 받되 verified=false로 기록한다.
 *
 * <p>GET /api/admin/cafe24/webhooks — 운영자용 수신 이력(증빙·디버그).
 */
@RestController
public class Cafe24WebhookController {

    private final Cafe24WebhookService webhooks;
    private final Cafe24Properties props;

    public Cafe24WebhookController(Cafe24WebhookService webhooks,
                                 Cafe24Properties props) {
        this.webhooks = webhooks;
        this.props = props;
    }

    @PostMapping("/api/cafe24/webhook/{token}")
    public ResponseEntity<Map<String, Object>> receive(
            @PathVariable String token,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        // 시크릿이 설정돼 있고 토큰이 다르면 404 — 등록 URL만이 수신 통로
        if (!props.webhookSecret().isBlank()
                && !props.webhookSecret().equals(token)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("code", "NOT_FOUND"));
        }
        return ResponseEntity.ok(
                webhooks.process(token, body, request.getRemoteAddr()));
    }

    @GetMapping("/api/admin/cafe24/webhooks")
    public Map<String, Object> list(
            @RequestParam(defaultValue = "50") int limit) {
        return webhooks.listEvents(limit);
    }

    @ExceptionHandler(Cafe24WebhookException.class)
    public ResponseEntity<Map<String, Object>> onError(
            Cafe24WebhookException e) {
        HttpStatus st = switch (e.code()) {
            case "WEBHOOK_MALL_MISMATCH" -> HttpStatus.FORBIDDEN;
            case "RATE_LIMITED" -> HttpStatus.TOO_MANY_REQUESTS;
            default -> HttpStatus.BAD_REQUEST;
        };
        return ResponseEntity.status(st).body(Map.of("code", e.code()));
    }
}
