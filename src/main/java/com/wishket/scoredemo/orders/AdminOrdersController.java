package com.wishket.scoredemo.orders;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** 운영자 전용 API — ROLE_OPERATOR만 접근. */
@RestController
public class AdminOrdersController {

    private final JdbcTemplate jdbc;

    public AdminOrdersController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/admin/orders")
    public Map<String, Object> allOrders() {
        Map<Long, List<String>> products = new HashMap<>();
        jdbc.queryForList("SELECT order_id, product_id FROM order_item "
                + "ORDER BY order_id, id").forEach(row -> products.computeIfAbsent(
                ((Number) row.get("order_id")).longValue(), id -> new ArrayList<>())
                .add((String) row.get("product_id")));
        List<Map<String, Object>> orders = jdbc.queryForList(
                "SELECT id, buyer_id, status, created_at FROM orders ORDER BY id")
                .stream().map(o -> {
                    var v = new java.util.LinkedHashMap<String, Object>();
                    v.put("id", o.get("id"));
                    v.put("buyerId", o.get("buyer_id"));
                    v.put("status", o.get("status"));
                    v.put("createdAt", OrdersController.iso(o.get("created_at")));
                    v.put("productIds", products.getOrDefault(
                            ((Number) o.get("id")).longValue(), List.of()));
                    return (Map<String, Object>) v;
                }).toList();
        return Map.of("orders", orders);
    }

    /**
     * M2-5 운영자 읽기 전용 상세 — 항목별 entitlement·사본·다운로드 시도 이력.
     * 객체 키 등 스토리지 식별자는 응답에 포함하지 않는다.
     */
    @GetMapping("/api/admin/orders/{id}")
    public Map<String, Object> orderDetail(@PathVariable long id) {
        var order = jdbc.queryForList(
                "SELECT id, buyer_id, status, created_at FROM orders WHERE id = ?",
                id);
        if (order.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var items = jdbc.queryForList(
                "SELECT oi.id AS item_id, oi.product_id, e.id AS ent_id, "
                        + "e.status AS ent_status, e.expires_at, e.max_downloads, "
                        + "e.download_count, e.revoked_at "
                        + "FROM order_item oi "
                        + "LEFT JOIN entitlement e ON e.order_item_id = oi.id "
                        + "WHERE oi.order_id = ? ORDER BY oi.id",
                id);
        var itemViews = items.stream().map(this::adminItemView).toList();
        var o = order.get(0);
        var res = new java.util.LinkedHashMap<String, Object>();
        res.put("id", o.get("id"));
        res.put("buyerId", o.get("buyer_id"));
        res.put("status", o.get("status"));
        res.put("createdAt", OrdersController.iso(o.get("created_at")));
        res.put("items", itemViews);
        return res;
    }

    private Map<String, Object> adminItemView(Map<String, Object> r) {
        long itemId = ((Number) r.get("item_id")).longValue();
        var item = new java.util.LinkedHashMap<String, Object>();
        item.put("id", itemId);
        item.put("productId", r.get("product_id"));

        // JDBC 드라이버가 BIGINT를 Long 외 타입으로 줄 수 있어 Number로 통일
        var entIdRaw = (Number) r.get("ent_id");
        Long entId = entIdRaw == null ? null : entIdRaw.longValue();
        if (entId != null) {
            int max = ((Number) r.get("max_downloads")).intValue();
            int count = ((Number) r.get("download_count")).intValue();
            var ent = new java.util.LinkedHashMap<String, Object>();
            ent.put("status", r.get("ent_status"));
            ent.put("expiresAt", OrdersController.iso(r.get("expires_at")));
            ent.put("maxDownloads", max);
            ent.put("downloadCount", count);
            ent.put("remainingDownloads", Math.max(0, max - count));
            ent.put("revokedAt", OrdersController.iso(r.get("revoked_at")));
            item.put("entitlement", ent);
            item.put("attempts", jdbc.queryForList(
                    "SELECT decision, reason, attempted_at FROM download_attempt "
                            + "WHERE entitlement_id = ? "
                            + "ORDER BY attempted_at, id", entId)
                    .stream().map(a -> {
                        var v = new java.util.LinkedHashMap<String, Object>();
                        v.put("decision", a.get("decision"));
                        v.put("reason", a.get("reason"));
                        v.put("attemptedAt",
                                OrdersController.iso(a.get("attempted_at")));
                        return (Map<String, Object>) v;
                    }).toList());
        } else {
            item.put("entitlement", null);
            item.put("attempts", List.of());
        }

        var copies = jdbc.queryForList(
                "SELECT status, asset_version, checksum, generated_at "
                        + "FROM watermarked_copy WHERE order_item_id = ? "
                        + "ORDER BY asset_version DESC LIMIT 1", itemId);
        if (!copies.isEmpty()) {
            var c = copies.get(0);
            var copy = new java.util.LinkedHashMap<String, Object>();
            copy.put("status", c.get("status"));
            copy.put("assetVersion", c.get("asset_version"));
            copy.put("checksum", c.get("checksum"));
            copy.put("generatedAt", OrdersController.iso(c.get("generated_at")));
            item.put("copy", copy);
        } else {
            item.put("copy", null);
        }

        // M3-1: 생성 파이프라인의 단계별 실패 기록 — 실패 사유/재시도 가능 여부
        item.put("copyAttempts", jdbc.queryForList(
                "SELECT stage, code, retryable, detail, created_at "
                        + "FROM copy_attempt WHERE order_item_id = ? "
                        + "ORDER BY created_at, id",
                itemId)
                .stream().map(a -> {
                    var v = new java.util.LinkedHashMap<String, Object>();
                    v.put("stage", a.get("stage"));
                    v.put("code", a.get("code"));
                    v.put("retryable", a.get("retryable"));
                    v.put("detail", a.get("detail"));
                    v.put("createdAt", OrdersController.iso(a.get("created_at")));
                    return (Map<String, Object>) v;
                }).toList());
        return item;
    }
}
