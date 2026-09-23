package com.wishket.scoredemo.seed;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 데모 주문 시드: buyer-a/b가 각각 다른 샘플 상품을 'paid' 주문으로 보유.
 * 반복 실행해도 중복되지 않는다(기존 buyer 주문이 있으면 스킵).
 */
@Service
@ConditionalOnProperty(name = "score.seed.enabled", havingValue = "true")
public class DemoDataSeeder {

    private static final Logger log = LoggerFactory.getLogger(DemoDataSeeder.class);

    private final JdbcTemplate jdbc;

    public DemoDataSeeder(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void run() {
        seedOrder("buyer-a", "prod-score-001");
        seedOrder("buyer-b", "prod-score-002");
    }

    private void seedOrder(String buyerId, String productId) {
        Integer existing = jdbc.queryForObject(
                "SELECT count(*) FROM orders WHERE buyer_id = ?", Integer.class, buyerId);
        if (existing != null && existing > 0) {
            return;
        }
        Long orderId = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES (?, 'paid') RETURNING id",
                Long.class, buyerId);
        Long itemId = jdbc.queryForObject(
                "INSERT INTO order_item(order_id, product_id) VALUES (?, ?) RETURNING id",
                Long.class, orderId, productId);
        jdbc.update("INSERT INTO entitlement(order_item_id, status, max_downloads) "
                        + "VALUES (?, 'active', 5) ON CONFLICT (order_item_id) DO NOTHING",
                itemId);
        log.info("데모 주문 시드: {} → {}", buyerId, productId);
    }
}
