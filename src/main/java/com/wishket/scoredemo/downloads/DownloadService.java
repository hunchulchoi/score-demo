package com.wishket.scoredemo.downloads;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.wishket.scoredemo.copies.CopyService;
import com.wishket.scoredemo.storage.StorageProperties;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

/**
 * M2-2: 다운로드 요청 판정. 인증 주체의 소유권 → 주문 상태 → entitlement
 * 상태/만료/횟수 → 사본 준비 순으로 검사한다.
 *
 * <p>타인 주문·없는 주문·타 주문 항목은 모두 NOT_FOUND로 통일해 존재 여부를
 * 새지 않는다. 거부는 안정된 코드(UPPER_SNAKE)로 반환하고, entitlement가
 * 있는 요청은 download_attempt에 감사 기록한다.
 */
@Service
public class DownloadService {

    private static final Logger log = LoggerFactory.getLogger(DownloadService.class);

    public record Decision(Kind kind, String code, Long entitlementId,
                           Integer remainingDownloads, Instant expiresAt,
                           String objectKey, String productId) {
        public enum Kind {ALLOWED, DENIED, NOT_FOUND}

        static Decision notFound() {
            return new Decision(Kind.NOT_FOUND, "NOT_FOUND", null, null, null,
                    null, null);
        }

        static Decision denied(String code, Long entitlementId) {
            return new Decision(Kind.DENIED, code, entitlementId, null, null,
                    null, null);
        }
    }

    /** 판정 결과 + 허용 시 열린 객체 스트림과 다운로드 파일명.
     * stream이 null이 아니면 호출자가 닫는다. */
    public record OpenResult(Decision decision,
                             ResponseInputStream<GetObjectResponse> stream,
                             Long contentLength,
                             DownloadFileName.Name fileName) {}

    private final JdbcTemplate jdbc;
    private final CopyService copies;
    private final S3Client s3;
    private final StorageProperties storage;
    private final DownloadProperties props;
    private final Clock clock;

    public DownloadService(JdbcTemplate jdbc, CopyService copies, S3Client s3,
                           StorageProperties storage, DownloadProperties props,
                           Clock clock) {
        this.jdbc = jdbc;
        this.copies = copies;
        this.s3 = s3;
        this.storage = storage;
        this.props = props;
        this.clock = clock;
    }

    public Decision evaluate(long orderId, long orderItemId, String buyerId) {
        var rows = jdbc.queryForList(
                "SELECT o.status AS order_status, oi.product_id, "
                        + "e.id AS entitlement_id, e.status AS ent_status, "
                        + "e.expires_at, e.max_downloads, e.download_count "
                        + "FROM orders o "
                        + "JOIN order_item oi ON oi.order_id = o.id "
                        + "LEFT JOIN entitlement e ON e.order_item_id = oi.id "
                        + "WHERE o.id = ? AND oi.id = ? AND o.buyer_id = ?",
                orderId, orderItemId, buyerId);
        if (rows.isEmpty()) {
            // 타인 주문·없는 주문·타 주문 항목 — 구분 없이 404
            log.info("다운로드 404: order={} item={}", orderId, orderItemId);
            return Decision.notFound();
        }
        Map<String, Object> row = rows.get(0);

        if (!"paid".equals(row.get("order_status"))) {
            // 결제 전·환불·취소 — 사본이 있어도 거부
            return deny(row, "ORDER_NOT_PAID", orderId, orderItemId);
        }
        Long entId = (Long) row.get("entitlement_id");
        if (entId == null) {
            return deny(row, "ENTITLEMENT_MISSING", orderId, orderItemId);
        }
        String entStatus = (String) row.get("ent_status");
        switch (entStatus) {
            case "revoked" -> {
                return deny(row, "ENTITLEMENT_REVOKED", orderId, orderItemId);
            }
            case "expired" -> {
                return deny(row, "ENTITLEMENT_EXPIRED", orderId, orderItemId);
            }
            case "exhausted" -> {
                return deny(row, "ENTITLEMENT_EXHAUSTED", orderId, orderItemId);
            }
            case "active" -> { /* 계속 */ }
            default -> {
                return deny(row, "ENTITLEMENT_INACTIVE", orderId, orderItemId);
            }
        }
        Instant expiresAt = toInstant(row.get("expires_at"));
        if (expiresAt != null) {
            boolean expired = props.isExpiryInclusive()
                    ? Instant.now(clock).isAfter(expiresAt)
                    : !Instant.now(clock).isBefore(expiresAt);
            if (expired) {
                return deny(row, "ENTITLEMENT_EXPIRED", orderId, orderItemId);
            }
        }
        int max = ((Number) row.get("max_downloads")).intValue();
        int count = ((Number) row.get("download_count")).intValue();
        if (count >= max) {
            return deny(row, "DOWNLOAD_LIMIT_EXCEEDED", orderId, orderItemId);
        }
        // 사본이 없으면 여기서 생성을 시도한다 — 생성 중인 사본은 완료까지 대기
        CopyService.Copy copy;
        try {
            copy = copies.getOrCreate(orderItemId);
        } catch (RuntimeException e) {
            log.warn("사본 준비 실패 order={} item={}", orderId, orderItemId);
            return deny(row, "COPY_NOT_READY", orderId, orderItemId);
        }
        if (copy == null || !"ready".equals(copy.status())) {
            return deny(row, "COPY_NOT_READY", orderId, orderItemId);
        }
        // 'allowed' 감사는 open()에서 조건부 UPDATE 성공 후에만 기록한다 —
        // 객체 없음·차감 경합으로 실제 전송이 거부된 요청이 허용으로 남지 않게
        return new Decision(Decision.Kind.ALLOWED, "ALLOWED", entId,
                max - count, expiresAt, copy.objectKey(),
                (String) row.get("product_id"));
    }

    /**
     * 판정 → private 객체 스트림 열기 → 카운트 차감 → 반환.
     * 카운트는 응답 시작 시점에 조건부 UPDATE로 차감한다 —
     * {@code status='active' AND download_count < max_downloads}와 만료 경계를
     * 다시 만족하는 행만 갱신되므로 동시 요청이 한도나 기한을 초과하지 않는다.
     * 차감 뒤 클라이언트가 중단해도 카운트는 소비된 것으로 간주한다(응답 시작 기준).
     */
    public OpenResult open(long orderId, long orderItemId, String buyerId) {
        Decision d = evaluate(orderId, orderItemId, buyerId);
        if (d.kind() != Decision.Kind.ALLOWED) {
            return new OpenResult(d, null, null, null);
        }
        // 스트림을 먼저 연다 — 객체가 없으면 카운트를 소비하지 않고 거부
        ResponseInputStream<GetObjectResponse> obj;
        try {
            obj = s3.getObject(GetObjectRequest.builder()
                    .bucket(storage.bucketCopies()).key(d.objectKey()).build());
        } catch (NoSuchKeyException e) {
            // 스토리지 식별자는 로그에 남기지 않는다 — 조회는 항목 id로 추적
            log.warn("ready 사본의 객체 없음 order={} item={}",
                    orderId, orderItemId);
            return new OpenResult(denyDelivery(d.entitlementId(), "COPY_NOT_READY"),
                    null, null, null);
        } catch (SdkException e) {
            // MinIO/S3 장애 — 500 대신 거부 코드로 응답, 카운트 미소비
            log.warn("사본 객체 조회 실패 order={} item={}: {}",
                    orderId, orderItemId, e.getClass().getSimpleName());
            return new OpenResult(denyDelivery(d.entitlementId(), "STORAGE_ERROR"),
                    null, null, null);
        }
        // 조건부 차감 — 권한 상태·횟수·만료와 주문 상태를 같은 UPDATE에서
        // 재확인해 판정↔차감 사이의 환불/취소·만료 경합을 막는다.
        int updated;
        try {
            String expiryOperator = props.isExpiryInclusive() ? ">=" : ">";
            updated = jdbc.update(
                    "UPDATE entitlement e SET download_count = e.download_count + 1, "
                            + "status = CASE WHEN e.download_count + 1 >= e.max_downloads "
                            + "THEN 'exhausted' ELSE e.status END "
                            + "FROM order_item oi, orders o "
                            + "WHERE e.id = ? AND e.status = 'active' "
                            + "AND e.download_count < e.max_downloads "
                            + "AND (e.expires_at IS NULL OR e.expires_at "
                            + expiryOperator + " ?) "
                            + "AND oi.id = e.order_item_id AND o.id = oi.order_id "
                            + "AND o.status = 'paid'",
                    d.entitlementId(), Timestamp.from(Instant.now(clock)));
        } catch (RuntimeException e) {
            // 차감 실패 시 열린 S3 스트림 누수 방지
            closeQuietly(obj);
            throw e;
        }
        if (updated == 0) {
            // 판정과 차감 사이에 소진/회수/환불/만료됨 — 실제 사유를 재판정
            closeQuietly(obj);
            var fresh = evaluate(orderId, orderItemId, buyerId);
            if (fresh.kind() == Decision.Kind.ALLOWED) {
                // 상태가 즉시 원복된 드문 경합 — 열린 스트림 없이 허용하지 않는다
                fresh = denyDelivery(d.entitlementId(), "DOWNLOAD_LIMIT_EXCEEDED");
            }
            return new OpenResult(fresh, null, null, null);
        }
        // 차감 성공 = 응답 시작 — 이제야 'allowed' 감사를 기록한다
        jdbc.update("INSERT INTO download_attempt(entitlement_id, decision, reason) "
                + "VALUES (?, 'allowed', NULL)", d.entitlementId());
        return new OpenResult(d, obj, obj.response().contentLength(),
                    DownloadFileName.of(d.productId(),
                            CopyService.traceIdFor(orderItemId),
                            Instant.now(clock)));
    }

    /**
     * M3-1: 응답 시작(카운트 차감) 후의 스트리밍 중단을 'failed'로 기록한다.
     * 카운트는 되돌리지 않는다(M2-3 응답 시작 기준). 중단은 일시적이므로
     * retryable=true — 구매자의 다음 다운로드 요청이 재시도 역할을 한다.
     * 감사 전용이며 기록 실패는 전파하지 않는다.
     */
    public void recordStreamFailure(Long entitlementId) {
        if (entitlementId == null) {
            return;
        }
        try {
            jdbc.update("INSERT INTO download_attempt(entitlement_id, decision, "
                    + "reason, retryable) "
                    + "VALUES (?, 'failed', 'STREAM_INTERRUPTED', true)",
                    entitlementId);
        } catch (RuntimeException e) {
            log.warn("스트리밍 중단 감사 기록 실패: ent={}", entitlementId);
        }
    }

    private static void closeQuietly(ResponseInputStream<GetObjectResponse> obj) {
        try {
            obj.close();
        } catch (java.io.IOException ignored) {
        }
    }

    /** 스트리밍 단계의 거부 — 판정 단계 거부와 동일하게 감사 기록 */
    private Decision denyDelivery(Long entitlementId, String code) {
        if (entitlementId != null) {
            jdbc.update("INSERT INTO download_attempt(entitlement_id, decision, reason) "
                    + "VALUES (?, 'denied', ?)", entitlementId, code);
        }
        return Decision.denied(code, entitlementId);
    }

    private Decision deny(Map<String, Object> row, String code,
                          long orderId, long orderItemId) {
        Long entId = (Long) row.get("entitlement_id");
        if (entId != null) {
            jdbc.update("INSERT INTO download_attempt(entitlement_id, decision, reason) "
                    + "VALUES (?, 'denied', ?)", entId, code);
        } else {
            // entitlement가 없는 경로는 FK 때문에 감사 행을 못 만든다 — 식별자를 로그로 남김
            log.info("다운로드 거부: code={} order={} item={}",
                    code, orderId, orderItemId);
        }
        return Decision.denied(code, entId);
    }

    /** JDBC 드라이버가 timestamptz를 Timestamp 또는 OffsetDateTime으로 줄 수 있어 둘 다 처리 */
    private static Instant toInstant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof java.sql.Timestamp t) {
            return t.toInstant();
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (value instanceof java.time.LocalDateTime ldt) {
            return ldt.toInstant(java.time.ZoneOffset.UTC);
        }
        throw new IllegalArgumentException("시간 타입 미지원: " + value.getClass());
    }
}
