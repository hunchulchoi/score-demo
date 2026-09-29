package com.wishket.scoredemo.cafe24;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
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
 * M4-3: 카페24 실시간 웹훅 수신 — mall_id 출처 검증, 내용 해시 중복 제거,
 * event_code → M2 이벤트 계약 매핑.
 */
@Testcontainers(disabledWithoutDocker = true)
class Cafe24WebhookServiceTest {

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate jdbc;

    static final Cafe24Properties PROPS = new Cafe24Properties(
            "nettlica", "cid", "csec",
            "https://app.example/oauth/cafe24/callback",
            "mall.read_order", "2026-09-01", "test-token-key",
            "whsec-123");

    Cafe24WebhookService service;

    @BeforeAll
    static void migrate() {
        var ds = new DriverManagerDataSource(
                pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        jdbc = new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).load().migrate();
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM cafe24_webhook_event");
        service = new Cafe24WebhookService(jdbc, PROPS,
                new tools.jackson.databind.ObjectMapper(), 60,
                () -> 1_727_000_000_000L);
    }

    Map<String, Object> orderEvent(int eventNo, String eventCode,
                                   String orderId, String updated) {
        return Map.of("event_no", eventNo, "resource", Map.of(
                "mall_id", "nettlica", "event_shop_no", "1",
                "event_code", eventCode, "order_id", orderId,
                "updated_date", updated));
    }

    @Test
    void recordsValidOrderEvent() {
        var res = service.process("whsec-123", 
                orderEvent(90025, "paid_order", "20260928-0000001",
                        "2026-09-28T12:00:00+09:00"), "10.0.0.1");

        assertThat(res.get("result")).isEqualTo("recorded");
        assertThat(res.get("mapped")).isEqualTo("payment.approved");
        var row = jdbc.queryForMap(
                "SELECT * FROM cafe24_webhook_event");
        assertThat(row.get("mall_id")).isEqualTo("nettlica");
        assertThat(row.get("order_id")).isEqualTo("20260928-0000001");
        assertThat(row.get("event_code")).isEqualTo("paid_order");
        assertThat(row.get("duplicate_of")).isNull();
        assertThat((String) row.get("payload"))
                .contains("\"event_no\":90025");
    }

    @Test
    void duplicateResendIsRecordedAsDuplicate() {
        var body = orderEvent(90025, "paid_order", "20260928-0000001",
                "2026-09-28T12:00:00+09:00");
        var first = service.process("whsec-123", body, "10.0.0.1");
        var second = service.process("whsec-123", body, "10.0.0.1");

        assertThat(second.get("result")).isEqualTo("duplicate");
        assertThat(second.get("originalId")).isEqualTo(first.get("id"));
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM cafe24_webhook_event", Integer.class))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM cafe24_webhook_event "
                        + "WHERE duplicate_of IS NOT NULL", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void sameCodeAtDifferentTimestampIsNotDuplicate() {
        // 동일 주문이 다른 시각에 같은 전이를 다시 거치는 경우(입금 취소→재입금)
        var a = service.process("whsec-123", orderEvent(90025, "paid_order", "ORD-1",
                "2026-09-28T12:00:00+09:00"), "10.0.0.1");
        var b = service.process("whsec-123", orderEvent(90025, "paid_order", "ORD-1",
                "2026-09-28T15:00:00+09:00"), "10.0.0.1");

        assertThat(a.get("result")).isEqualTo("recorded");
        assertThat(b.get("result")).isEqualTo("recorded");
    }

    @Test
    void rejectsOtherMall() {
        var body = Map.of("event_no", 90025, "resource",
                Map.of("mall_id", "othermall", "event_code", "paid_order",
                        "order_id", "X"));
        assertThatThrownBy(() -> service.process("whsec-123", body, "1.1.1.1"))
                .isInstanceOf(Cafe24WebhookException.class)
                .hasMessageContaining("MALL_MISMATCH");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM cafe24_webhook_event", Integer.class))
                .isZero();
    }

    @Test
    void rejectsMalformedBody() {
        assertThatThrownBy(() -> service.process("whsec-123", Map.of("event_no", 90025),
                "1.1.1.1"))
                .isInstanceOf(Cafe24WebhookException.class)
                .hasMessageContaining("WEBHOOK_MALFORMED");
    }

    @Test
    void mapsEventCodesToM2Contract() {
        assertThat(service.process("whsec-123", orderEvent(90023, "create_order", "O1",
                "t1"), "x").get("mapped")).isEqualTo("pending");
        assertThat(service.process("whsec-123", orderEvent(90025, "paid_order", "O2",
                "t2"), "x").get("mapped")).isEqualTo("payment.approved");
        assertThat(service.process("whsec-123", orderEvent(90029, "refund_order", "O3",
                "t3"), "x").get("mapped")).isEqualTo("payment.cancelled");
        assertThat(service.process("whsec-123", orderEvent(90026, "cancellation_complete",
                "O4", "t4"), "x").get("mapped"))
                .isEqualTo("payment.cancelled");
        assertThat(service.process("whsec-123", orderEvent(90027, "return_order_request",
                "O5", "t5"), "x").get("mapped"))
                .isEqualTo("claim_in_progress");
        assertThat(service.process("whsec-123", orderEvent(90024, "shipping_start", "O6",
                "t6"), "x").get("mapped")).isEqualTo("observed:90024");
    }

    @Test
    void secretMatchMarksVerified() {
        var res = service.process("whsec-123",
                orderEvent(90025, "paid_order", "O9", "t"), "x");
        assertThat(res.get("verified")).isEqualTo(true);
        assertThat(jdbc.queryForObject(
                "SELECT verified FROM cafe24_webhook_event", Boolean.class))
                .isTrue();
    }

    @Test
    void wrongTokenStillRecordsButUnverified() {
        // 컨트롤러는 404를 돌리지만, 서비스 단독 호출은 verified=false로 기록
        var res = service.process("wrong-token",
                orderEvent(90025, "paid_order", "O10", "t"), "x");
        assertThat(res.get("verified")).isEqualTo(false);
    }

    @Test
    void rateLimitRejectsBurst() {
        service = new Cafe24WebhookService(jdbc, PROPS,
                new tools.jackson.databind.ObjectMapper(), 2,
                () -> 1_727_000_000_000L); // 고정 시각 — 분 경계 플레이크 방지
        service.process("whsec-123", orderEvent(90025, "paid_order", "A", "t1"), "9.9.9.9");
        service.process("whsec-123", orderEvent(90025, "paid_order", "B", "t2"), "9.9.9.9");
        assertThatThrownBy(() -> service.process("whsec-123",
                orderEvent(90025, "paid_order", "C", "t3"), "9.9.9.9"))
                .isInstanceOf(Cafe24WebhookException.class)
                .hasMessageContaining("RATE_LIMITED");
        // 다른 IP는 영향 없음
        service.process("whsec-123", orderEvent(90025, "paid_order", "D", "t4"), "8.8.8.8");
    }

    @Test
    void storedPayloadStripsPii() {
        var body = Map.of("event_no", 90025, "resource", Map.of(
                "mall_id", "nettlica", "event_code", "paid_order",
                "order_id", "O-PII", "member_name", "홍길동",
                "phone", "010-1234-5678", "email", "a@b.c",
                "items", java.util.List.of(Map.of(
                        "product_no", 11, "buyer_name", "홍길동"))));
        service.process("whsec-123", body, "x");
        String payload = jdbc.queryForObject(
                "SELECT payload FROM cafe24_webhook_event", String.class);
        assertThat(payload).doesNotContain("홍길동")
                .doesNotContain("010-1234-5678")
                .doesNotContain("a@b.c")
                .contains("[REDACTED]")
                .contains("O-PII");
    }

    @Test
    void listEventsShowsHistory() {
        service.process("whsec-123", orderEvent(90025, "paid_order", "O1", "t1"), "x");
        service.process("whsec-123", orderEvent(90025, "paid_order", "O1", "t1"), "x");
        var res = service.listEvents(10);
        @SuppressWarnings("unchecked")
        var events = (java.util.List<Map<String, Object>>) res.get("events");
        assertThat(events).hasSize(2);
        assertThat(events.get(0).get("duplicateOf")).isNotEqualTo(0);
    }
}
