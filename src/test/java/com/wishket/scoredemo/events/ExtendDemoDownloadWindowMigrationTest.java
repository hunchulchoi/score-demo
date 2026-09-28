package com.wishket.scoredemo.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class ExtendDemoDownloadWindowMigrationTest {

    @Test
    void extendsApprovedActiveRightsWithoutReopeningDeniedDemoStates() {
        try (var pg = new PostgreSQLContainer<>("postgres:17-alpine")) {
            pg.start();
            var ds = new DriverManagerDataSource(pg.getJdbcUrl(),
                    pg.getUsername(), pg.getPassword());
            Flyway.configure().dataSource(ds).target("8").load().migrate();
            var jdbc = new JdbcTemplate(ds);

            long approved = order(jdbc, "paid", "prod-score-001", "active");
            jdbc.update("INSERT INTO processed_event(event_id, event_type, order_id, "
                    + "order_status, result) VALUES ('approved', 'payment.approved', "
                    + "?, 'paid', 'applied')", approved);
            long deniedDemo = order(jdbc, "paid", "prod-score-005", "active");
            long revoked = order(jdbc, "refunded", "prod-score-002", "revoked");
            jdbc.update("INSERT INTO processed_event(event_id, event_type, order_id, "
                    + "order_status, result) VALUES ('revoked', 'payment.approved', "
                    + "?, 'paid', 'applied')", revoked);

            Flyway.configure().dataSource(ds).load().migrate();

            assertThat(expiry(jdbc, approved))
                    .isEqualTo(Instant.parse("2026-10-31T15:00:00Z"));
            assertThat(expiry(jdbc, deniedDemo))
                    .isEqualTo(Instant.parse("2026-09-24T00:00:00Z"));
            assertThat(expiry(jdbc, revoked))
                    .isEqualTo(Instant.parse("2026-09-24T00:00:00Z"));
        }
    }

    private long order(JdbcTemplate jdbc, String orderStatus, String productId,
                       String entitlementStatus) {
        Long orderId = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES ('buyer-a', ?) RETURNING id",
                Long.class, orderStatus);
        Long itemId = jdbc.queryForObject("INSERT INTO order_item(order_id, product_id) "
                + "VALUES (?, ?) RETURNING id", Long.class, orderId, productId);
        jdbc.update("INSERT INTO entitlement(order_item_id, status, expires_at, "
                + "max_downloads) VALUES (?, ?, ? , 5)", itemId,
                entitlementStatus,
                Timestamp.from(Instant.parse("2026-09-24T00:00:00Z")));
        return orderId;
    }

    private Instant expiry(JdbcTemplate jdbc, long orderId) {
        return jdbc.queryForObject("SELECT e.expires_at FROM entitlement e "
                + "JOIN order_item i ON i.id = e.order_item_id WHERE i.order_id = ?",
                Timestamp.class, orderId).toInstant();
    }
}
