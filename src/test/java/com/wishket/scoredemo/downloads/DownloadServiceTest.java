package com.wishket.scoredemo.downloads;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.wishket.scoredemo.copies.CopyService;
import com.wishket.scoredemo.downloads.DownloadService.Decision;
import com.wishket.scoredemo.downloads.DownloadService.Decision.Kind;

/**
 * M2-2: 다운로드 판정 — 소유권(IDOR), 주문 상태, entitlement 상태,
 * 만료 경계, 다운로드 횟수, 사본 준비 상태를 검증한다.
 */
@Testcontainers(disabledWithoutDocker = true)
class DownloadServiceTest {

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate jdbc;
    static final AtomicInteger seq = new AtomicInteger();
    static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-09-23T12:00:00Z"), ZoneOffset.UTC);

    CopyService copies = mock(CopyService.class);
    DownloadService service;

    @BeforeAll
    static void migrate() {
        var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        jdbc = new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).load().migrate();
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM download_attempt");
        jdbc.update("DELETE FROM watermarked_copy");
        jdbc.update("DELETE FROM entitlement");
        jdbc.update("DELETE FROM order_item");
        jdbc.update("DELETE FROM orders");
        service = new DownloadService(jdbc, copies, new DownloadProperties(), CLOCK);
    }

    private long[] orderWithItem(String buyer, String status) {
        Long orderId = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES (?, ?) RETURNING id",
                Long.class, buyer, status);
        Long itemId = jdbc.queryForObject(
                "INSERT INTO order_item(order_id, product_id) VALUES (?, ?) RETURNING id",
                Long.class, orderId, "prod-t-" + seq.incrementAndGet());
        return new long[]{orderId, itemId};
    }

    private long entitlement(long itemId, String status, Timestamp expiresAt,
                             int max, int count) {
        Long id = jdbc.queryForObject(
                "INSERT INTO entitlement(order_item_id, status, expires_at, "
                        + "max_downloads, download_count) VALUES (?,?,?,?,?) RETURNING id",
                Long.class, itemId, status, expiresAt, max, count);
        return id;
    }

    private void readyCopy() {
        when(copies.getOrCreate(anyLong())).thenReturn(
                new CopyService.Copy(1, 0, "prod", 1, "copies/x.pdf", "sha", "ready",
                        java.time.OffsetDateTime.now()));
    }

    private int attemptCount(long entitlementId, String decision) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM download_attempt WHERE entitlement_id = ? "
                        + "AND decision = ?", Integer.class, entitlementId, decision);
    }

    // ---- 존재 여부 누출 방지 ----

    @Test
    void foreignOrMissingOrderIsNotFound() {
        long[] a = orderWithItem("buyer-a", "paid");
        long[] b = orderWithItem("buyer-b", "paid");

        // 타인 주문, 없는 주문, 다른 주문의 항목 — 모두 NOT_FOUND로 동일
        assertThat(service.evaluate(b[0], b[1], "buyer-a").kind())
                .isEqualTo(Kind.NOT_FOUND);
        assertThat(service.evaluate(999999L, 999999L, "buyer-a").kind())
                .isEqualTo(Kind.NOT_FOUND);
        assertThat(service.evaluate(a[0], b[1], "buyer-a").kind())
                .isEqualTo(Kind.NOT_FOUND);
    }

    // ---- 주문/권한 상태 ----

    @Test
    void pendingOrderDeniedBeforePayment() {
        long[] o = orderWithItem("buyer-a", "pending");
        readyCopy();

        var d = service.evaluate(o[0], o[1], "buyer-a");

        assertThat(d.kind()).isEqualTo(Kind.DENIED);
        assertThat(d.code()).isEqualTo("ORDER_NOT_PAID");
    }

    @Test
    void refundedOrderDeniedEvenIfCopyReady() {
        // 환불 후에는 사본이 준비돼 있어도 거부
        long[] o = orderWithItem("buyer-a", "refunded");
        entitlement(o[1], "revoked", null, 5, 0);
        readyCopy();

        var d = service.evaluate(o[0], o[1], "buyer-a");

        assertThat(d.kind()).isEqualTo(Kind.DENIED);
        assertThat(d.code()).isEqualTo("ORDER_NOT_PAID");
    }

    @Test
    void cancelledOrderDenied() {
        long[] o = orderWithItem("buyer-a", "cancelled");
        readyCopy();

        var d = service.evaluate(o[0], o[1], "buyer-a");
        assertThat(d.kind()).isEqualTo(Kind.DENIED);
        assertThat(d.code()).isEqualTo("ORDER_NOT_PAID");
    }

    @Test
    void paidWithoutEntitlementDenied() {
        long[] o = orderWithItem("buyer-a", "paid");

        var d = service.evaluate(o[0], o[1], "buyer-a");

        assertThat(d.kind()).isEqualTo(Kind.DENIED);
        assertThat(d.code()).isEqualTo("ENTITLEMENT_MISSING");
        // entitlement가 없어 감사 행은 만들 수 없다 — 누출 방지와 일치
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM download_attempt", Integer.class)).isZero();
    }

    @Test
    void expiredStatusEntitlementDenied() {
        long[] o = orderWithItem("buyer-a", "paid");
        entitlement(o[1], "expired", null, 5, 0);
        readyCopy();

        var d = service.evaluate(o[0], o[1], "buyer-a");
        assertThat(d.kind()).isEqualTo(Kind.DENIED);
        assertThat(d.code()).isEqualTo("ENTITLEMENT_EXPIRED");
    }

    @Test
    void revokedEntitlementDenied() {
        // 주문이 paid인데 entitlement가 revoked인 불일치 상태도 거부
        long[] o = orderWithItem("buyer-a", "paid");
        long ent = entitlement(o[1], "revoked", null, 5, 0);
        readyCopy();

        var d = service.evaluate(o[0], o[1], "buyer-a");

        assertThat(d.kind()).isEqualTo(Kind.DENIED);
        assertThat(d.code()).isEqualTo("ENTITLEMENT_REVOKED");
        assertThat(attemptCount(ent, "denied")).isEqualTo(1);
    }

    // ---- 만료 경계 ----

    @Test
    void expiryBoundaryIsExclusiveByDefault() {
        long[] o = orderWithItem("buyer-a", "paid");
        // expires_at == now → 거부(만료 시각부터 무효)
        entitlement(o[1], "active", Timestamp.from(Instant.now(CLOCK)), 5, 0);
        readyCopy();

        assertThat(service.evaluate(o[0], o[1], "buyer-a").code())
                .isEqualTo("ENTITLEMENT_EXPIRED");
    }

    @Test
    void futureExpiryAllowed() {
        long[] o = orderWithItem("buyer-a", "paid");
        entitlement(o[1], "active",
                Timestamp.from(Instant.now(CLOCK).plusSeconds(3600)), 5, 0);
        readyCopy();

        var d = service.evaluate(o[0], o[1], "buyer-a");
        assertThat(d.kind()).isEqualTo(Kind.ALLOWED);
    }

    @Test
    void expiryBoundaryConfigurableToInclusive() {
        var inclusive = new DownloadProperties();
        inclusive.setExpiryInclusive(true);
        service = new DownloadService(jdbc, copies, inclusive, CLOCK);
        long[] o = orderWithItem("buyer-a", "paid");
        entitlement(o[1], "active", Timestamp.from(Instant.now(CLOCK)), 5, 0);
        readyCopy();

        assertThat(service.evaluate(o[0], o[1], "buyer-a").kind())
                .isEqualTo(Kind.ALLOWED);
    }

    // ---- 횟수 ----

    @Test
    void exhaustedCountDenied() {
        long[] o = orderWithItem("buyer-a", "paid");
        entitlement(o[1], "active", null, 5, 5);
        readyCopy();

        var d = service.evaluate(o[0], o[1], "buyer-a");
        assertThat(d.kind()).isEqualTo(Kind.DENIED);
        assertThat(d.code()).isEqualTo("DOWNLOAD_LIMIT_EXCEEDED");
    }

    @Test
    void exhaustedStatusDenied() {
        long[] o = orderWithItem("buyer-a", "paid");
        entitlement(o[1], "exhausted", null, 5, 5);
        readyCopy();

        assertThat(service.evaluate(o[0], o[1], "buyer-a").code())
                .isEqualTo("ENTITLEMENT_EXHAUSTED");
    }

    @Test
    void zeroAndPartialCountsAllowed() {
        readyCopy();
        long[] o1 = orderWithItem("buyer-a", "paid");
        entitlement(o1[1], "active", null, 5, 0);
        var d0 = service.evaluate(o1[0], o1[1], "buyer-a");
        assertThat(d0.kind()).isEqualTo(Kind.ALLOWED);
        assertThat(d0.remainingDownloads()).isEqualTo(5);

        long[] o2 = orderWithItem("buyer-a", "paid");
        entitlement(o2[1], "active", null, 5, 4);
        var d4 = service.evaluate(o2[0], o2[1], "buyer-a");
        assertThat(d4.kind()).isEqualTo(Kind.ALLOWED);
        assertThat(d4.remainingDownloads()).isEqualTo(1);
    }

    // ---- 사본 준비 상태 ----

    @Test
    void unreadyCopyDenied() {
        long[] o = orderWithItem("buyer-a", "paid");
        entitlement(o[1], "active", null, 5, 0);
        when(copies.getOrCreate(anyLong())).thenReturn(
                new CopyService.Copy(1, 0, "prod", 1, "k", "s", "failed",
                        java.time.OffsetDateTime.now()));

        var d = service.evaluate(o[0], o[1], "buyer-a");
        assertThat(d.kind()).isEqualTo(Kind.DENIED);
        assertThat(d.code()).isEqualTo("COPY_NOT_READY");
    }

    @Test
    void copyGenerationFailureDenied() {
        long[] o = orderWithItem("buyer-a", "paid");
        entitlement(o[1], "active", null, 5, 0);
        when(copies.getOrCreate(anyLong()))
                .thenThrow(new IllegalStateException("s3 down"));

        var d = service.evaluate(o[0], o[1], "buyer-a");
        assertThat(d.code()).isEqualTo("COPY_NOT_READY");
    }

    // ---- 감사 로그 ----

    @Test
    void allowedAndDeniedAttemptsAreAudited() {
        long[] o = orderWithItem("buyer-a", "paid");
        long ent = entitlement(o[1], "active", null, 5, 0);
        readyCopy();

        service.evaluate(o[0], o[1], "buyer-a");
        assertThat(attemptCount(ent, "allowed")).isEqualTo(1);

        jdbc.update("UPDATE entitlement SET status='revoked' WHERE id=?", ent);
        service.evaluate(o[0], o[1], "buyer-a");
        assertThat(attemptCount(ent, "denied")).isEqualTo(1);
        String reason = jdbc.queryForObject(
                "SELECT reason FROM download_attempt WHERE entitlement_id = ? "
                        + "AND decision = 'denied'", String.class, ent);
        assertThat(reason).isEqualTo("ENTITLEMENT_REVOKED");
    }

    @Test
    void notFoundAttemptsAreNotPersisted() {
        // entitlement가 없는 경로는 감사 행을 만들 수 없다(FK) — 누출 방지와 일치
        service.evaluate(1L, 1L, "buyer-a");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM download_attempt", Integer.class)).isZero();
    }
}
