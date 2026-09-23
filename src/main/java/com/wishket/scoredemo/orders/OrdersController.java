package com.wishket.scoredemo.orders;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 구매자 주문 API. 인증된 principal(buyer-a/b)만 신뢰 — 요청 파라미터의
 * buyerId 같은 값은 받지도 않고 무시한다.
 */
@RestController
public class OrdersController {

    private final JdbcTemplate jdbc;

    public OrdersController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/orders")
    public Map<String, Object> myOrders(@AuthenticationPrincipal UserDetails user) {
        List<Map<String, Object>> orders = jdbc.queryForList(
                "SELECT id, status, created_at FROM orders WHERE buyer_id = ? "
                        + "ORDER BY id", user.getUsername());
        return Map.of("orders", orders);
    }

    @GetMapping("/api/orders/{id}")
    public Map<String, Object> myOrder(@AuthenticationPrincipal UserDetails user,
                                       @PathVariable long id) {
        // 타인 주문 존재 여부를 새지 않도록 404로 통일
        var rows = jdbc.queryForList(
                "SELECT o.id, o.status, o.created_at, oi.id AS order_item_id, "
                        + "oi.product_id FROM orders o "
                        + "LEFT JOIN order_item oi ON oi.order_id = o.id "
                        + "WHERE o.id = ? AND o.buyer_id = ?",
                id, user.getUsername());
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var first = rows.get(0);
        var items = rows.stream()
                .filter(r -> r.get("order_item_id") != null)
                .map(r -> Map.<String, Object>of(
                        "id", r.get("order_item_id"),
                        "productId", r.get("product_id")))
                .toList();
        return Map.of(
                "id", first.get("id"),
                "status", first.get("status"),
                "createdAt", first.get("created_at"),
                "items", items);
    }
}
