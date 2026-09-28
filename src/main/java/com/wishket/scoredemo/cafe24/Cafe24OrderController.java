package com.wishket.scoredemo.cafe24;

import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 카페24 주문 조회 (M4-3, 운영자 전용 — /api/admin/** 인가 규칙). */
@RestController
public class Cafe24OrderController {

    private final Cafe24OrderService orders;

    public Cafe24OrderController(Cafe24OrderService orders) {
        this.orders = orders;
    }

    @GetMapping("/api/admin/cafe24/orders")
    public Map<String, Object> list(
            @RequestParam(name = "start_date") String startDate,
            @RequestParam(name = "end_date") String endDate,
            @RequestParam(defaultValue = "20") int limit) {
        return orders.listOrders(startDate, endDate, limit);
    }

    @GetMapping("/api/admin/cafe24/orders/{orderId}")
    public Map<String, Object> get(@PathVariable String orderId) {
        return orders.getOrder(orderId);
    }

    @ExceptionHandler(Cafe24OAuthException.class)
    public ResponseEntity<Map<String, Object>> onError(
            Cafe24OAuthException e) {
        HttpStatus st = switch (e.code()) {
            case "NOT_CONNECTED", "REAUTH_REQUIRED" -> HttpStatus.CONFLICT;
            case "RATE_LIMITED" -> HttpStatus.TOO_MANY_REQUESTS;
            case "BAD_DATE_RANGE" -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.BAD_GATEWAY;
        };
        return ResponseEntity.status(st).body(Map.of("code", e.code()));
    }
}
