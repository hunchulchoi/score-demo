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
        jdbc.update("DELETE FROM copy_attempt");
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
    void seedsAttemptHistoryPerReason() {
        new DemoDataSeeder(jdbc).run();

        String at = "SELECT count(*) FROM download_attempt da "
                + "JOIN entitlement e ON e.id = da.entitlement_id "
                + "JOIN order_item i ON i.id = e.order_item_id "
                + "JOIN orders o ON o.id = i.order_id "
                + "WHERE o.buyer_id = 'buyer-a' AND i.product_id = ? AND ";
        // 환불 주문: 이전 다운로드 1건(allowed) + 환불 후 재시도 ORDER_NOT_PAID
        assertThat(jdbc.queryForObject(at
                + "da.decision = 'allowed'", Integer.class,
                "prod-score-004")).isEqualTo(1);
        assertThat(jdbc.queryForObject(at
                + "da.decision = 'denied' AND da.reason = 'ORDER_NOT_PAID'",
                Integer.class, "prod-score-004")).isEqualTo(1);
        // 만료 권한: 정상 다운로드 이력 + 만료 후 거부
        assertThat(jdbc.queryForObject(at
                + "da.decision = 'denied' AND da.reason = 'ENTITLEMENT_EXPIRED'",
                Integer.class, "prod-score-005")).isEqualTo(1);
        // 소진 권한: 2회 허용(=download_count) + 소진 거부
        assertThat(jdbc.queryForObject(at
                + "da.decision = 'allowed'", Integer.class,
                "prod-score-006")).isEqualTo(2);
        assertThat(jdbc.queryForObject(at
                + "da.decision = 'denied' AND da.reason = 'ENTITLEMENT_EXHAUSTED'",
                Integer.class, "prod-score-006")).isEqualTo(1);
        // 구매자 화면 남은 횟수와 이력 일치: 소진은 2/2
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM entitlement e JOIN order_item i "
                        + "ON i.id = e.order_item_id "
                        + "WHERE i.product_id = 'prod-score-006' "
                        + "AND e.download_count = 2 AND e.max_downloads = 2",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void attemptTimestampsPrecedeRevokeAndExpiry() {
        new DemoDataSeeder(jdbc).run();

        // 환불 주문: allowed < revoked_at < denied(ORDER_NOT_PAID)
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM entitlement e JOIN order_item i "
                        + "ON i.id = e.order_item_id "
                        + "JOIN download_attempt da ON da.entitlement_id = e.id "
                        + "WHERE i.product_id = 'prod-score-004' "
                        + "AND ((da.decision = 'allowed' "
                        + "       AND da.attempted_at < e.revoked_at) "
                        + "  OR (da.decision = 'denied' "
                        + "       AND da.attempted_at > e.revoked_at))",
                Integer.class)).isEqualTo(2);
        // 만료 주문: allowed < expires_at < denied(ENTITLEMENT_EXPIRED)
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM entitlement e JOIN order_item i "
                        + "ON i.id = e.order_item_id "
                        + "JOIN download_attempt da ON da.entitlement_id = e.id "
                        + "WHERE i.product_id = 'prod-score-005' "
                        + "AND ((da.decision = 'allowed' "
                        + "       AND da.attempted_at < e.expires_at) "
                        + "  OR (da.decision = 'denied' "
                        + "       AND da.attempted_at > e.expires_at))",
                Integer.class)).isEqualTo(2);
        // 소진 주문: allowed 둘 다 denied 이전
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM entitlement e JOIN order_item i "
                        + "ON i.id = e.order_item_id "
                        + "JOIN download_attempt da ON da.entitlement_id = e.id "
                        + "WHERE i.product_id = 'prod-score-006' AND "
                        + "da.decision = 'allowed' AND da.attempted_at < "
                        + "(SELECT min(attempted_at) FROM download_attempt "
                        + " WHERE entitlement_id = e.id AND decision='denied')",
                Integer.class)).isEqualTo(2);
        // 주문 생성 시각은 가장 이른 시도 이력보다 앞서야 한다
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM orders o JOIN order_item i "
                        + "ON i.order_id = o.id WHERE i.product_id IN "
                        + "('prod-score-004','prod-score-005','prod-score-006') "
                        + "AND o.created_at < (SELECT min(da.attempted_at) "
                        + " FROM download_attempt da JOIN entitlement e "
                        + " ON e.id = da.entitlement_id "
                        + " WHERE e.order_item_id = i.id)",
                Integer.class)).isEqualTo(3);
    }

    @Test
    void seedsCopyAttemptFailures() {
        new DemoDataSeeder(jdbc).run();

        String at = "SELECT count(*) FROM copy_attempt ca "
                + "JOIN order_item i ON i.id = ca.order_item_id "
                + "WHERE i.product_id = ? AND ca.stage = ? AND ca.code = ? "
                + "AND ca.retryable = ?";
        // 재시도 가능 실패(S3)와 재시도 불가 실패(PDF 거부) 각 1건
        assertThat(jdbc.queryForObject(at, Integer.class, "prod-score-006",
                "upload", "S3_ERROR", true)).isEqualTo(1);
        assertThat(jdbc.queryForObject(at, Integer.class, "prod-score-007",
                "render", "PDF_REJECTED", false)).isEqualTo(1);
    }

    @Test
    void seedingIsIdempotent() {
        var seeder = new DemoDataSeeder(jdbc);
        seeder.run();
        int orders = jdbc.queryForObject("SELECT count(*) FROM orders",
                Integer.class);
        int ents = jdbc.queryForObject("SELECT count(*) FROM entitlement",
                Integer.class);
        int attempts = jdbc.queryForObject(
                "SELECT count(*) FROM download_attempt", Integer.class);
        int copyAttempts = jdbc.queryForObject(
                "SELECT count(*) FROM copy_attempt", Integer.class);
        seeder.run();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders",
                Integer.class)).isEqualTo(orders);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM entitlement",
                Integer.class)).isEqualTo(ents);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM download_attempt",
                Integer.class)).isEqualTo(attempts);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM copy_attempt",
                Integer.class)).isEqualTo(copyAttempts);
    }
}
