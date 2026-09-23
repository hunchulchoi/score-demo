package com.wishket.scoredemo.events;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 로컬 전용 모의 결제 이벤트 API (OPERATOR 전용 — /api/admin/**).
 * 실 PG/카페24 웹훅이 아니라 상태 전이를 검증하기 위한 데모 엔드포인트다.
 */
@RestController
public class AdminEventsController {

    private final PaymentEventService events;

    public AdminEventsController(PaymentEventService events) {
        this.events = events;
    }

    public record EventRequest(String eventId, String type, Long orderId,
                               List<Long> orderItemIds) {}

    @PostMapping("/api/admin/events")
    public ResponseEntity<Map<String, Object>> post(@RequestBody EventRequest req) {
        var result = events.handle(new PaymentEventService.Request(
                req.eventId(), req.type(), req.orderId(), req.orderItemIds()));
        var body = Map.<String, Object>of(
                "eventId", String.valueOf(result.eventId()),
                "result", result.result(),
                "orderStatus", String.valueOf(result.orderStatus()),
                "detail", String.valueOf(result.detail()));
        // 적용(멱등 재전송 포함)은 200, 거부된 전이와 그 재전송은 409
        return ResponseEntity
                .status(result.applied() ? HttpStatus.OK : HttpStatus.CONFLICT)
                .body(body);
    }
}
