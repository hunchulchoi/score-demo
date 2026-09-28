package com.wishket.scoredemo.seed;

import static org.assertj.core.api.Assertions.assertThat;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * M2-5: UI에서 거부 사유를 재현할 데모 상태(환불·만료·소진)가 시드되고
 * 멱등인지 검증한다.
 */
@Testcontainers(disabledWithoutDocker = true)
class DemoDataSeederTest {

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(),
                pg.getPassword());
        jdbc = new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).load().migrate();
    }

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM download_attempt");
        jdbc.update("DELETE FROM watermarked_copy");
        jdbc.update("DELETE FROM entitlement");
        jdbc.update("DELETE FROM order_item");
        jdbc.update("DELETE FROM orders");
    }

    @Test
    void seedsDeniedStatesForUiReproduction() {
        new DemoDataSeeder(jdbc).run();

        // 결제 전 재현용 pending 주문 (기존 동작)
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM orders WHERE buyer_id='buyer-a' AND status='pending'",
                Integer.class)).isEqualTo(1);

        // 환불/만료/소진 거부 재현용 주문
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM orders o JOIN order_item i ON i.order_id=o.id "
                        + "JOIN entitlement e ON e.order_item_id=i.id "
                        + "WHERE o.buyer_id='buyer-a' AND o.status='refunded' "
                        + "AND e.status='revoked' AND e.revoked_at IS NOT NULL",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForList(
                "SELECT i.product_id FROM orders o "
                        + "JOIN order_item i ON i.order_id=o.id "
                        + "JOIN entitlement e ON e.order_item_id=i.id "
                        + "WHERE o.buyer_id='buyer-a' AND o.status='paid' "
                        + "AND e.status='active' AND e.expires_at < now() "
                        + "ORDER BY i.product_id", String.class))
                .containsExactly("prod-score-003", "prod-score-005",
                        "prod-score-007");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM orders o JOIN order_item i ON i.order_id=o.id "
                        + "JOIN entitlement e ON e.order_item_id=i.id "
                        + "WHERE o.buyer_id='buyer-a' AND o.status='paid' "
                        + "AND e.status='exhausted' "
                        + "AND e.download_count = e.max_downloads",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void seedingIsIdempotent() {
        var seeder = new DemoDataSeeder(jdbc);
        seeder.run();
        int orders = jdbc.queryForObject("SELECT count(*) FROM orders",
                Integer.class);
        int ents = jdbc.queryForObject("SELECT count(*) FROM entitlement",
                Integer.class);
        seeder.run();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders",
                Integer.class)).isEqualTo(orders);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM entitlement",
                Integer.class)).isEqualTo(ents);
    }
}
