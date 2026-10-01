package com.wishket.scoredemo.downloads;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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
    software.amazon.awssdk.services.s3.S3Client s3 =
            mock(software.amazon.awssdk.services.s3.S3Client.class);
    java.util.Map<String, byte[]> objects;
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
        objects = new java.util.concurrent.ConcurrentHashMap<>();
        var props = new com.wishket.scoredemo.storage.StorageProperties(
                null, null, null, null, null, "score-demo-copies", false);
        service = new DownloadService(jdbc, copies, s3, props,
                new DownloadProperties(), CLOCK);
        // 가짜 S3: 키 있으면 바이트 스트림, 없으면 NoSuchKeyException
        when(s3.getObject(org.mockito.ArgumentMatchers.any(
                software.amazon.awssdk.services.s3.model.GetObjectRequest.class)))
                .thenAnswer(inv -> {
                    var req = (software.amazon.awssdk.services.s3.model.GetObjectRequest)
                            inv.getArgument(0);
                    byte[] bytes = objects.get(req.key());
                    if (bytes == null) {
                        throw software.amazon.awssdk.services.s3.model
                                .NoSuchKeyException.builder().build();
                    }
                    return new software.amazon.awssdk.core.ResponseInputStream<>(
                            software.amazon.awssdk.services.s3.model.GetObjectResponse
                                    .builder().contentLength((long) bytes.length).build(),
                            software.amazon.awssdk.http.AbortableInputStream.create(
                                    new java.io.ByteArrayInputStream(bytes)));
                });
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
        objects.put("copies/x.pdf", "%PDF-fake".getBytes());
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
    void expiryCrossingDuringObjectOpenDoesNotConsumeOrDeliver() {
        Instant boundary = Instant.parse("2026-10-31T15:00:00Z");
        Clock crossingClock = mock(Clock.class);
        when(crossingClock.instant()).thenReturn(boundary.minusNanos(1), boundary);
        var storage = new com.wishket.scoredemo.storage.StorageProperties(
                null, null, null, null, null, "score-demo-copies", false);
        service = new DownloadService(jdbc, copies, s3, storage,
                new DownloadProperties(), crossingClock);
        long[] o = orderWithItem("buyer-a", "paid");
        long ent = entitlement(o[1], "active", Timestamp.from(boundary), 5, 0);
        readyCopy();

        var result = service.open(o[0], o[1], "buyer-a");

        assertThat(result.decision().code()).isEqualTo("ENTITLEMENT_EXPIRED");
        assertThat(result.stream()).isNull();
        assertThat(jdbc.queryForObject("SELECT download_count FROM entitlement "
                + "WHERE id = ?", Integer.class, ent)).isZero();
    }

    @Test
    void allowedDownloadCarriesTitleIdTimestampFileName() throws Exception {
        long[] o = orderWithItem("buyer-a", "paid");
        entitlement(o[1], "active", null, 5, 0);
        readyCopy();

        var result = service.open(o[0], o[1], "buyer-a");

        assertThat(result.decision().kind()).isEqualTo(Kind.ALLOWED);
        var name = result.fileName();
        // {제목}_{traceId}_{날짜}_{시각}.pdf — CLOCK 고정값의 KST 시각
        // 알 수 없는 상품(prod-t-N)은 productId가 제목 대신 쓰인다
        assertThat(name.utf8()).matches("prod-t-\\d+_TRC-[0-9A-F]{12}"
                + "_2026-09-23_21-00-00\\.pdf");
        assertThat(name.contentDisposition())
                .contains("attachment")
                .contains("filename=\"" + name.ascii() + "\"")
                .contains("filename*=UTF-8''");
        result.stream().close();
    }

    @Test
    void expiryBoundaryConfigurableToInclusive() {
        var inclusive = new DownloadProperties();
        inclusive.setExpiryInclusive(true);
        var sp = new com.wishket.scoredemo.storage.StorageProperties(
                null, null, null, null, null, "score-demo-copies", false);
        service = new DownloadService(jdbc, copies, s3, sp, inclusive, CLOCK);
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
    void allowedAndDeniedAttemptsAreAudited() throws Exception {
        long[] o = orderWithItem("buyer-a", "paid");
        long ent = entitlement(o[1], "active", null, 5, 0);
        readyCopy();

        // 'allowed' 감사는 조건부 차감 성공 후에만 기록된다 — 판정만으로는 안 남음
        service.open(o[0], o[1], "buyer-a").stream().close();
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

    // ---- M2-3: 스트리밍과 카운트 ----

    private long[] paidOrderWithEntitlement(int max, int count) {
        long[] o = orderWithItem("buyer-a", "paid");
        entitlement(o[1], "active", null, max, count);
        return o;
    }

    private int downloadCount(long orderItemId) {
        return jdbc.queryForObject(
                "SELECT download_count FROM entitlement WHERE order_item_id = ?",
                Integer.class, orderItemId);
    }

    @Test
    void openStreamsObjectAndConsumesCount() throws Exception {
        long[] o = paidOrderWithEntitlement(5, 0);
        readyCopy();

        var res = service.open(o[0], o[1], "buyer-a");

        assertThat(res.decision().kind()).isEqualTo(Kind.ALLOWED);
        try (var in = res.stream()) {
            assertThat(in.readAllBytes()).isEqualTo("%PDF-fake".getBytes());
        }
        assertThat(res.contentLength()).isEqualTo(9);
        assertThat(downloadCount(o[1])).isEqualTo(1);
    }

    @Test
    void lastDownloadFlipsStatusToExhausted() throws Exception {
        long[] o = paidOrderWithEntitlement(1, 0);
        readyCopy();

        service.open(o[0], o[1], "buyer-a").stream().close();

        String status = jdbc.queryForObject(
                "SELECT status FROM entitlement WHERE order_item_id = ?",
                String.class, o[1]);
        assertThat(status).isEqualTo("exhausted");
        // 다음 요청은 판정 단계에서 거부
        assertThat(service.open(o[0], o[1], "buyer-a").decision().code())
                .isEqualTo("ENTITLEMENT_EXHAUSTED");
    }

    @Test
    void deniedRequestsDoNotConsumeCount() {
        long[] o = paidOrderWithEntitlement(5, 0);
        // 사본 없음 → COPY_NOT_READY, 카운트 불변
        var res = service.open(o[0], o[1], "buyer-a");
        assertThat(res.decision().kind()).isEqualTo(Kind.DENIED);
        assertThat(downloadCount(o[1])).isZero();
    }

    @Test
    void missingObjectDoesNotConsumeCount() {
        // ready 행은 있지만 S3 객체가 없는 경합/손상 케이스
        long[] o = paidOrderWithEntitlement(5, 0);
        when(copies.getOrCreate(anyLong())).thenReturn(
                new CopyService.Copy(1, o[1], "prod", 1, "copies/gone.pdf", "sha",
                        "ready", java.time.OffsetDateTime.now()));

        var res = service.open(o[0], o[1], "buyer-a");

        assertThat(res.decision().kind()).isEqualTo(Kind.DENIED);
        assertThat(res.decision().code()).isEqualTo("COPY_NOT_READY");
        assertThat(res.stream()).isNull();
        assertThat(downloadCount(o[1])).isZero();
        // 실패한 요청은 허용 감사로 남지 않는다 — denied + 사유만 기록
        long ent = jdbc.queryForObject(
                "SELECT id FROM entitlement WHERE order_item_id = ?",
                Long.class, o[1]);
        assertThat(attemptCount(ent, "allowed")).isZero();
        assertThat(attemptCount(ent, "denied")).isEqualTo(1);
    }

    @Test
    void logsDoNotLeakObjectKey() {
        // 저장소 식별자는 사용자 표면과 로그 양쪽에서 숨겨야 한다
        long[] o = paidOrderWithEntitlement(5, 0);
        when(copies.getOrCreate(anyLong())).thenReturn(
                new CopyService.Copy(1, o[1], "prod", 1, "copies/secret-key.pdf", "sha",
                        "ready", java.time.OffsetDateTime.now()));
        // S3 장애 메시지에도 키가 포함될 수 있으므로 주입해 함께 확인한다
        when(s3.getObject(org.mockito.ArgumentMatchers.any(
                software.amazon.awssdk.services.s3.model.GetObjectRequest.class)))
                .thenThrow(software.amazon.awssdk.services.s3.model.S3Exception
                        .builder().message("no key copies/secret-key.pdf")
                        .statusCode(404).build());

        var logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(DownloadService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<
                ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            service.open(o[0], o[1], "buyer-a");
        } finally {
            logger.detachAppender(appender);
        }

        for (var e : appender.list) {
            assertThat(e.getFormattedMessage())
                    .doesNotContain("copies/secret-key.pdf")
                    .doesNotContain("score-demo-copies");
        }
    }

    @Test
    void s3ErrorDeniedWithoutCount() {
        // MinIO 장애 등 NoSuchKeyException 외 오류 — 500이 아니라 거부, 카운트 미소비
        long[] o = paidOrderWithEntitlement(5, 0);
        readyCopy();
        when(s3.getObject(org.mockito.ArgumentMatchers.any(
                software.amazon.awssdk.services.s3.model.GetObjectRequest.class)))
                .thenThrow(software.amazon.awssdk.services.s3.model.S3Exception
                        .builder().message("boom").statusCode(503).build());

        var res = service.open(o[0], o[1], "buyer-a");

        assertThat(res.decision().kind()).isEqualTo(Kind.DENIED);
        assertThat(res.decision().code()).isEqualTo("STORAGE_ERROR");
        assertThat(downloadCount(o[1])).isZero();
        assertThat(attemptCount(
                jdbc.queryForObject("SELECT id FROM entitlement WHERE order_item_id = ?",
                        Long.class, o[1]), "allowed")).isZero();
    }

    @Test
    void updateRaceReEvaluatesToRealReason() {
        // 판정 통과 뒤 차감 UPDATE 사이에 entitlement가 회수된 경합을 재현 —
        // updated=0이면 재판정해 실제 사유(ENTITLEMENT_REVOKED)를 돌려준다
        long[] o = paidOrderWithEntitlement(5, 0);
        long ent = jdbc.queryForObject(
                "SELECT id FROM entitlement WHERE order_item_id = ?",
                Long.class, o[1]);
        readyCopy();
        JdbcTemplate spyJdbc = org.mockito.Mockito.spy(jdbc);
        org.mockito.Mockito.doAnswer(inv -> {
            jdbc.update("UPDATE entitlement SET status='revoked' WHERE id=?", ent);
            return 0;
        }).when(spyJdbc).update(org.mockito.ArgumentMatchers.startsWith(
                "UPDATE entitlement e SET"), org.mockito.ArgumentMatchers.eq(ent),
                org.mockito.ArgumentMatchers.any(Timestamp.class));
        var spyService = new DownloadService(spyJdbc, copies, s3,
                new com.wishket.scoredemo.storage.StorageProperties(
                        null, null, null, null, null, "score-demo-copies", false),
                new DownloadProperties(), CLOCK);

        var res = spyService.open(o[0], o[1], "buyer-a");

        assertThat(res.decision().kind()).isEqualTo(Kind.DENIED);
        assertThat(res.decision().code()).isEqualTo("ENTITLEMENT_REVOKED");
        assertThat(res.stream()).isNull();
        assertThat(downloadCount(o[1])).isZero();
    }

    @Test
    void updateRaceRejectsRefundBetweenJudgeAndDecrement() {
        // 판정 통과 뒤 차감 UPDATE 사이에 주문이 환불된 경합을 재현 —
        // 조건부 UPDATE의 paid 재확인이 걸러 재판정은 ORDER_NOT_PAID
        long[] o = paidOrderWithEntitlement(5, 0);
        long ent = jdbc.queryForObject(
                "SELECT id FROM entitlement WHERE order_item_id = ?",
                Long.class, o[1]);
        readyCopy();
        JdbcTemplate spyJdbc = org.mockito.Mockito.spy(jdbc);
        org.mockito.Mockito.doAnswer(inv -> {
            jdbc.update("UPDATE orders SET status='refunded' WHERE id=?", o[0]);
            return 0;
        }).when(spyJdbc).update(org.mockito.ArgumentMatchers.startsWith(
                "UPDATE entitlement e SET"), org.mockito.ArgumentMatchers.eq(ent),
                org.mockito.ArgumentMatchers.any(Timestamp.class));
        var spyService = new DownloadService(spyJdbc, copies, s3,
                new com.wishket.scoredemo.storage.StorageProperties(
                        null, null, null, null, null, "score-demo-copies", false),
                new DownloadProperties(), CLOCK);

        var res = spyService.open(o[0], o[1], "buyer-a");

        assertThat(res.decision().kind()).isEqualTo(Kind.DENIED);
        assertThat(res.decision().code()).isEqualTo("ORDER_NOT_PAID");
        assertThat(downloadCount(o[1])).isZero();
    }

    @Test
    void interruptedDownloadStillConsumesCount() throws Exception {
        // 응답 시작(차감 성공) 후 클라이언트가 중간에 닫아도 카운트는 소비된 채로 남고,
        // 재시도는 새 다운로드로 다시 차감된다
        long[] o = paidOrderWithEntitlement(5, 0);
        readyCopy();

        var r1 = service.open(o[0], o[1], "buyer-a");
        try (var in = r1.stream()) {
            in.readNBytes(2); // 일부만 읽고 중단
        }
        assertThat(downloadCount(o[1])).isEqualTo(1);

        var r2 = service.open(o[0], o[1], "buyer-a");
        assertThat(r2.decision().kind()).isEqualTo(Kind.ALLOWED);
        r2.stream().close();
        assertThat(downloadCount(o[1])).isEqualTo(2);
    }

    @Test
    void raceAtLastSlotAllowsExactlyOne() {
        // max=1, 두 요청 동시 — 하나만 스트림을 얻는다
        long[] o = paidOrderWithEntitlement(1, 0);
        readyCopy();

        var r1 = service.open(o[0], o[1], "buyer-a");
        var r2 = service.open(o[0], o[1], "buyer-a");

        // r1이 이미 허용돼 카운트 차감 → r2는 판정 단계에서 거부
        assertThat(r1.decision().kind()).isEqualTo(Kind.ALLOWED);
        assertThat(r2.decision().kind()).isEqualTo(Kind.DENIED);
        assertThat(downloadCount(o[1])).isEqualTo(1);
    }

    @Test
    void concurrentDownloadsNeverExceedMax() throws Exception {
        // 20개 동시 요청, max=5 — 정확히 5개만 스트림을 얻는다
        long[] o = paidOrderWithEntitlement(5, 0);
        readyCopy();
        var pool = Executors.newFixedThreadPool(20);
        var ready = new CountDownLatch(20);
        var allowed = new AtomicInteger();
        var denied = new AtomicInteger();
        for (int i = 0; i < 20; i++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    ready.await();
                    var r = service.open(o[0], o[1], "buyer-a");
                    if (r.decision().kind() == Kind.ALLOWED) {
                        allowed.incrementAndGet();
                        r.stream().close();
                    } else {
                        denied.incrementAndGet();
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        assertThat(allowed.get()).isEqualTo(5);
        assertThat(denied.get()).isEqualTo(15);
        assertThat(downloadCount(o[1])).isEqualTo(5);
    }

    @Test
    void largeFileStreamsFully() throws Exception {
        byte[] big = new byte[8 * 1024 * 1024]; // 8MB
        java.util.Arrays.fill(big, (byte) 'x');
        long[] o = paidOrderWithEntitlement(5, 0);
        objects.put("copies/big.pdf", big);
        when(copies.getOrCreate(anyLong())).thenReturn(
                new CopyService.Copy(1, o[1], "prod", 1, "copies/big.pdf", "sha",
                        "ready", java.time.OffsetDateTime.now()));

        var res = service.open(o[0], o[1], "buyer-a");
        try (var in = res.stream()) {
            assertThat(in.readAllBytes()).hasSize(big.length);
        }
        assertThat(res.contentLength()).isEqualTo(big.length);
    }
}
