package com.wishket.scoredemo.orders;

import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 운영자 전용 API — ROLE_OPERATOR만 접근. */
@RestController
public class AdminOrdersController {

    private final JdbcTemplate jdbc;

    public AdminOrdersController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/admin/orders")
    public Map<String, Object> allOrders() {
        List<Map<String, Object>> orders = jdbc.queryForList(
                "SELECT id, buyer_id, status, created_at FROM orders ORDER BY id");
        return Map.of("orders", orders);
    }
}
