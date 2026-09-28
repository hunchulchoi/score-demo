package com.wishket.scoredemo.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * M2-1: 모의 결제·환불 이벤트의 권한 상태 전이.
 * eventId 멱등성, 역순/불법 전이 거부·기록, 부분취소 범위, 동시 이벤트를 검증한다.
 */
@Testcontainers(disabledWithoutDocker = true)
class PaymentEventServiceTest {

    @Test
    void demoDownloadWindowEndsAfterOctoberThirtyFirstInKorea() {
        assertThat(PaymentEventService.entitlementExpiry(
                Instant.parse("2026-09-23T12:00:00Z")))
                .isEqualTo(Instant.parse("2026-10-31T15:00:00Z"));
        // 10월 중 승인된 주문의 기존 30일 권한은 줄이지 않는다.
        assertThat(PaymentEventService.entitlementExpiry(
                Instant.parse("2026-10-10T00:00:00Z")))
                .isEqualTo(Instant.parse("2026-11-09T00:00:00Z"));
        assertThat(PaymentEventService.entitlementExpiry(
                Instant.parse("2026-10-31T15:00:00Z")))
                .isEqualTo(Instant.parse("2026-11-30T15:00:00Z"));
    }

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate jdbc;
    static final AtomicInteger seq = new AtomicInteger();

    PaymentEventService service;

    @BeforeAll
    static void migrate() {
        var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        jdbc = new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).load().migrate();
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM processed_event");
        jdbc.update("DELETE FROM download_attempt");
        jdbc.update("DELETE FROM watermarked_copy");
        jdbc.update("DELETE FROM entitlement");
        jdbc.update("DELETE FROM order_item");
        jdbc.update("DELETE FROM orders");
        service = new PaymentEventService(jdbc,
                new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    private long order(String buyer, String status, String... productIds) {
        Long orderId = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES (?, ?) RETURNING id",
                Long.class, buyer, status);
        for (String p : productIds) {
            jdbc.update("INSERT INTO order_item(order_id, product_id) VALUES (?, ?)",
                    orderId, p);
        }
        return orderId;
    }

    private List<Long> itemIds(long orderId) {
        return jdbc.queryForList(
                "SELECT id FROM order_item WHERE order_id = ? ORDER BY id",
                Long.class, orderId);
    }

    private String orderStatus(long orderId) {
        return jdbc.queryForObject("SELECT status FROM orders WHERE id = ?",
                String.class, orderId);
    }

    private List<String> entitlementStates(long orderId) {
        return jdbc.queryForList(
                "SELECT e.status FROM entitlement e JOIN order_item oi "
                        + "ON e.order_item_id = oi.id WHERE oi.order_id = ? "
                        + "ORDER BY oi.id", String.class, orderId);
    }

    @Test
    void approveActivatesEntitlementsAndMarksPaid() {
        long orderId = order("buyer-a", "pending", "prod-score-001", "prod-score-002");

        var result = service.handle(
                new PaymentEventService.Request("evt-1", "payment.approved", orderId, null));

        assertThat(result.result()).isEqualTo("applied");
        assertThat(orderStatus(orderId)).isEqualTo("paid");
        assertThat(entitlementStates(orderId)).containsExactly("active", "active");
        Integer expirations = jdbc.queryForObject(
                "SELECT count(*) FROM entitlement e JOIN order_item oi "
                        + "ON e.order_item_id = oi.id WHERE oi.order_id = ? "
                        + "AND e.expires_at IS NOT NULL AND e.max_downloads > 0",
                Integer.class, orderId);
        assertThat(expirations).isEqualTo(2);
    }

    @Test
    void pendingOrderHasNoEntitlement() {
        // 결제 확정 전에는 entitlement 자체가 없다 — 다운로드 불가의 기반
        long orderId = order("buyer-a", "pending", "prod-score-001");
        assertThat(entitlementStates(orderId)).isEmpty();
    }

    @Test
    void duplicateEventIdReturnsSameResultWithoutSideEffects() {
        long orderId = order("buyer-a", "pending", "prod-score-001");

        var first = service.handle(
                new PaymentEventService.Request("evt-dup", "payment.approved", orderId, null));
        var second = service.handle(
                new PaymentEventService.Request("evt-dup", "payment.approved", orderId, null));

        assertThat(first.result()).isEqualTo("applied");
        assertThat(second.result()).isEqualTo("applied");
        assertThat(second.orderStatus()).isEqualTo(first.orderStatus());
        assertThat(entitlementStates(orderId)).hasSize(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM processed_event WHERE event_id = 'evt-dup'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void duplicateRejectedEventIdReturnsSameRejection() {
        long orderId = order("buyer-a", "paid", "prod-score-001");

        var first = service.handle(new PaymentEventService.Request(
                "evt-illegal", "payment.approved", orderId, null));
        var second = service.handle(new PaymentEventService.Request(
                "evt-illegal", "payment.approved", orderId, null));

        assertThat(first.result()).isEqualTo("rejected");
        assertThat(second.result()).isEqualTo("rejected");
        assertThat(second.detail()).isEqualTo(first.detail());
    }

    @Test
    void approveOnNonPendingOrderRejectedAndRecorded() {
        long orderId = order("buyer-a", "paid", "prod-score-001");

        var result = service.handle(
                new PaymentEventService.Request("evt-2", "payment.approved", orderId, null));

        assertThat(result.result()).isEqualTo("rejected");
        assertThat(orderStatus(orderId)).isEqualTo("paid");
        assertThat(jdbc.queryForObject(
                "SELECT result FROM processed_event WHERE event_id = 'evt-2'",
                String.class)).isEqualTo("rejected");
    }

    @Test
    void cancelPendingOrderCancelsIt() {
        long orderId = order("buyer-a", "pending", "prod-score-001");

        var result = service.handle(new PaymentEventService.Request(
                "evt-3", "payment.cancelled", orderId, null));

        assertThat(result.result()).isEqualTo("applied");
        assertThat(orderStatus(orderId)).isEqualTo("cancelled");
    }

    @Test
    void cancelPaidOrderRefundsAndRevokesAll() {
        long orderId = order("buyer-a", "pending", "prod-score-001", "prod-score-002");
        service.handle(new PaymentEventService.Request(
                "evt-approve", "payment.approved", orderId, null));

        var result = service.handle(new PaymentEventService.Request(
                "evt-4", "payment.cancelled", orderId, null));

        assertThat(result.result()).isEqualTo("applied");
        assertThat(orderStatus(orderId)).isEqualTo("refunded");
        assertThat(entitlementStates(orderId)).containsExactly("revoked", "revoked");
        Integer revokedAt = jdbc.queryForObject(
                "SELECT count(*) FROM entitlement e JOIN order_item oi "
                        + "ON e.order_item_id = oi.id WHERE oi.order_id = ? "
                        + "AND e.revoked_at IS NOT NULL", Integer.class, orderId);
        assertThat(revokedAt).isEqualTo(2);
    }

    @Test
    void cancelOnRefundedOrderRejected() {
        long orderId = order("buyer-a", "pending", "prod-score-001");
        service.handle(new PaymentEventService.Request(
                "evt-a", "payment.approved", orderId, null));
        service.handle(new PaymentEventService.Request(
                "evt-b", "payment.cancelled", orderId, null));

        var result = service.handle(new PaymentEventService.Request(
                "evt-c", "payment.cancelled", orderId, null));

        assertThat(result.result()).isEqualTo("rejected");
        assertThat(orderStatus(orderId)).isEqualTo("refunded");
    }

    @Test
    void partialCancelRevokesOnlyTargetItems() {
        long orderId = order("buyer-a", "pending", "prod-score-001", "prod-score-002");
        service.handle(new PaymentEventService.Request(
                "evt-p", "payment.approved", orderId, null));
        List<Long> items = itemIds(orderId);

        var result = service.handle(new PaymentEventService.Request(
                "evt-partial", "payment.partially_cancelled", orderId,
                List.of(items.get(0))));

        assertThat(result.result()).isEqualTo("applied");
        assertThat(orderStatus(orderId)).isEqualTo("paid");
        assertThat(entitlementStates(orderId)).containsExactly("revoked", "active");
    }

    @Test
    void partialCancelOfAllItemsRefundsOrder() {
        long orderId = order("buyer-a", "pending", "prod-score-001", "prod-score-002");
        service.handle(new PaymentEventService.Request(
                "evt-pa", "payment.approved", orderId, null));

        var result = service.handle(new PaymentEventService.Request(
                "evt-pall", "payment.partially_cancelled", orderId, itemIds(orderId)));

        assertThat(result.result()).isEqualTo("applied");
        assertThat(orderStatus(orderId)).isEqualTo("refunded");
    }

    @Test
    void partialCancelOnPendingOrderRejectedAsDeferred() {
        // 결제 전 부분취소는 미정 정책 — 명시적 거부
        long orderId = order("buyer-a", "pending", "prod-score-001");

        var result = service.handle(new PaymentEventService.Request(
                "evt-pp", "payment.partially_cancelled", orderId, List.of(1L)));

        assertThat(result.result()).isEqualTo("rejected");
        assertThat(orderStatus(orderId)).isEqualTo("pending");
    }

    @Test
    void partialCancelWithForeignItemRejected() {
        long orderId = order("buyer-a", "pending", "prod-score-001");
        long other = order("buyer-b", "pending", "prod-score-002");
        service.handle(new PaymentEventService.Request(
                "evt-fp", "payment.approved", orderId, null));
        Long foreignItem = itemIds(other).get(0);

        var result = service.handle(new PaymentEventService.Request(
                "evt-fp2", "payment.partially_cancelled", orderId,
                List.of(foreignItem)));

        assertThat(result.result()).isEqualTo("rejected");
        assertThat(orderStatus(orderId)).isEqualTo("paid");
        assertThat(entitlementStates(orderId)).containsExactly("active");
    }

    @Test
    void unknownOrderAndTypeRejected() {
        var missing = service.handle(new PaymentEventService.Request(
                "evt-m", "payment.approved", 999999L, null));
        assertThat(missing.result()).isEqualTo("rejected");

        var badType = service.handle(new PaymentEventService.Request(
                "evt-t", "payment.charged_back", null, null));
        assertThat(badType.result()).isEqualTo("rejected");
        // 미지 타입도 감사 기록된다
        assertThat(jdbc.queryForObject(
                "SELECT result FROM processed_event WHERE event_id = 'evt-t'",
                String.class)).isEqualTo("rejected");
    }

    @Test
    void missingEventIdRejectedWithoutRecord() {
        var result = service.handle(new PaymentEventService.Request(
                null, "payment.approved", 1L, null));
        assertThat(result.result()).isEqualTo("rejected");
        // eventId가 없어 기록 불가 — 크래시 없이 거부만
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM processed_event", Integer.class)).isZero();
    }

    @Test
    void missingTypeRejectedAndRecordedAsUnknown() {
        var result = service.handle(new PaymentEventService.Request(
                "evt-nt", null, 1L, null));
        assertThat(result.result()).isEqualTo("rejected");
        assertThat(jdbc.queryForObject(
                "SELECT event_type FROM processed_event WHERE event_id = 'evt-nt'",
                String.class)).isEqualTo("unknown");
    }

    @Test
    void sameEventIdWithDifferentPayloadRejected() {
        long orderId = order("buyer-a", "pending", "prod-score-001");
        service.handle(new PaymentEventService.Request(
                "evt-pm", "payment.approved", orderId, null));

        var mismatch = service.handle(new PaymentEventService.Request(
                "evt-pm", "payment.cancelled", orderId, null));

        assertThat(mismatch.result()).isEqualTo("rejected");
        assertThat(mismatch.detail()).contains("불일치");
        // 첫 이벤트의 적용 결과는 그대로
        assertThat(orderStatus(orderId)).isEqualTo("paid");
    }

    @Test
    void cancelOnCancelledOrderRejected() {
        long orderId = order("buyer-a", "pending", "prod-score-001");
        service.handle(new PaymentEventService.Request(
                "evt-c1", "payment.cancelled", orderId, null));

        var result = service.handle(new PaymentEventService.Request(
                "evt-c2", "payment.cancelled", orderId, null));

        assertThat(result.result()).isEqualTo("rejected");
        assertThat(orderStatus(orderId)).isEqualTo("cancelled");
    }

    @Test
    void partialCancelKeepsOrderPaidWhileUnrefundedItemsRemain() {
        // 다른 항목이 이미 expired면 active 0이어도 환불되지 않은 항목이 남은 것
        long orderId = order("buyer-a", "pending", "prod-score-001", "prod-score-002");
        service.handle(new PaymentEventService.Request(
                "evt-xp", "payment.approved", orderId, null));
        List<Long> items = itemIds(orderId);
        jdbc.update("UPDATE entitlement SET status = 'expired' "
                + "WHERE order_item_id = ?", items.get(0));

        var result = service.handle(new PaymentEventService.Request(
                "evt-xp2", "payment.partially_cancelled", orderId,
                List.of(items.get(1))));

        assertThat(result.result()).isEqualTo("applied");
        assertThat(orderStatus(orderId)).isEqualTo("paid");
        assertThat(entitlementStates(orderId)).containsExactly("expired", "revoked");
    }

    @Test
    void concurrentDuplicateEventIdAppliedOnce() throws Exception {
        long orderId = order("buyer-a", "pending", "prod-score-001", "prod-score-002");
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var results = new java.util.concurrent.CopyOnWriteArrayList<PaymentEventService.EventResult>();
        var errors = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
        for (int i = 0; i < 2; i++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    ready.await();
                    results.add(service.handle(new PaymentEventService.Request(
                            "evt-race", "payment.approved", orderId, null)));
                } catch (Throwable t) {
                    errors.add(t);
                }
            });
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        assertThat(errors).isEmpty();
        assertThat(results).hasSize(2);
        assertThat(results).allMatch(r -> "applied".equals(r.result()));
        assertThat(entitlementStates(orderId)).hasSize(2);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM processed_event WHERE event_id = 'evt-race'",
                Integer.class)).isEqualTo(1);
    }
}
