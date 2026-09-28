package com.wishket.scoredemo.cafe24;

import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 카페24 실시간 웹훅 수신 (M4-3).
 *
 * <p>POST /api/cafe24/webhook — 카페24에서 직접 호출하는 공개 경로.
 * 브라우저 세션이 아니라 resource.mall_id 일치로 출처를 검증한다(서명 없음).
 * 카페24는 2xx 외 응답 시 재시도하므로, 검증 통과 이벤트는 항상 200으로 ack
 * 하고 잘못된 본문/다른 몰은 400으로 명시한다.
 *
 * <p>GET /api/admin/cafe24/webhooks — 운영자용 수신 이력(증빙·디버그).
 */
@RestController
public class Cafe24WebhookController {

    private final Cafe24WebhookService webhooks;

    public Cafe24WebhookController(Cafe24WebhookService webhooks) {
        this.webhooks = webhooks;
    }

    @PostMapping("/api/cafe24/webhook")
    public Map<String, Object> receive(
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        return webhooks.process(body, request.getRemoteAddr());
    }

    @GetMapping("/api/admin/cafe24/webhooks")
    public Map<String, Object> list(
            @RequestParam(defaultValue = "50") int limit) {
        return webhooks.listEvents(limit);
    }

    @ExceptionHandler(Cafe24OAuthException.class)
    public ResponseEntity<Map<String, Object>> onError(
            Cafe24OAuthException e) {
        HttpStatus st = switch (e.code()) {
            case "WEBHOOK_MALL_MISMATCH" -> HttpStatus.FORBIDDEN;
            case "WEBHOOK_MALFORMED" -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.BAD_GATEWAY;
        };
        return ResponseEntity.status(st).body(Map.of("code", e.code()));
    }
}
