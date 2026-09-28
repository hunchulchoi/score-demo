package com.wishket.scoredemo.orders;

import java.util.ArrayList;
import java.util.HashMap;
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
        Map<Long, List<String>> products = new HashMap<>();
        jdbc.queryForList("SELECT i.order_id, i.product_id FROM order_item i "
                        + "JOIN orders o ON o.id = i.order_id "
                        + "WHERE o.buyer_id = ? ORDER BY i.order_id, i.id",
                user.getUsername()).forEach(row -> products.computeIfAbsent(
                ((Number) row.get("order_id")).longValue(), id -> new ArrayList<>())
                .add((String) row.get("product_id")));
        orders.forEach(order -> order.put("productIds", products.getOrDefault(
                ((Number) order.get("id")).longValue(), List.of())));
        return Map.of("orders", orders);
    }

    /**
     * 주문 상세 — 항목별 entitlement(상태·만료·남은 횟수)와 사본 상태를 담는다.
     * 객체 키·버킷명 등 스토리지 식별자는 응답에 포함하지 않는다(M2-5 화면용).
     */
    @GetMapping("/api/orders/{id}")
    public Map<String, Object> myOrder(@AuthenticationPrincipal UserDetails user,
                                       @PathVariable long id) {
        // 타인 주문 존재 여부를 새지 않도록 404로 통일
        var rows = jdbc.queryForList(
                "SELECT o.id, o.status, o.created_at, oi.id AS order_item_id, "
                        + "oi.product_id, e.status AS ent_status, e.expires_at, "
                        + "e.max_downloads, e.download_count, w.status AS copy_status "
                        + "FROM orders o "
                        + "LEFT JOIN order_item oi ON oi.order_id = o.id "
                        + "LEFT JOIN entitlement e ON e.order_item_id = oi.id "
                        + "LEFT JOIN LATERAL (SELECT status FROM watermarked_copy w "
                        + "  WHERE w.order_item_id = oi.id "
                        + "  ORDER BY w.asset_version DESC LIMIT 1) w ON true "
                        + "WHERE o.id = ? AND o.buyer_id = ? "
                        + "ORDER BY oi.id",
                id, user.getUsername());
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var first = rows.get(0);
        var items = rows.stream()
                .filter(r -> r.get("order_item_id") != null)
                .map(this::buyerItemView)
                .toList();
        return Map.of(
                "id", first.get("id"),
                "status", first.get("status"),
                "createdAt", first.get("created_at"),
                "items", items);
    }

    private Map<String, Object> buyerItemView(Map<String, Object> r) {
        var item = new java.util.LinkedHashMap<String, Object>();
        item.put("id", r.get("order_item_id"));
        item.put("productId", r.get("product_id"));
        if (r.get("ent_status") != null) {
            int max = ((Number) r.get("max_downloads")).intValue();
            int count = ((Number) r.get("download_count")).intValue();
            var ent = new java.util.LinkedHashMap<String, Object>();
            ent.put("status", r.get("ent_status"));
            ent.put("expiresAt", iso(r.get("expires_at")));
            ent.put("maxDownloads", max);
            ent.put("downloadCount", count);
            ent.put("remainingDownloads", Math.max(0, max - count));
            item.put("entitlement", ent);
        } else {
            item.put("entitlement", null);
        }
        item.put("copyStatus", r.get("copy_status"));
        return item;
    }

    static String iso(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof java.sql.Timestamp t) {
            return t.toInstant().toString();
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant().toString();
        }
        return String.valueOf(value);
    }
}
