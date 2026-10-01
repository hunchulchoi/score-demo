package com.wishket.scoredemo.copies;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.wishket.scoredemo.seed.SampleManifest;
import com.wishket.scoredemo.seed.SeedService;
import com.wishket.scoredemo.storage.StorageProperties;
import com.wishket.scoredemo.watermark.WatermarkService;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * M1-2: 주문 항목 × 원본 버전 키의 워터마크 사본 생성·저장.
 *
 * <p>흐름: generating 행 선점(UNIQUE로 동시 생성 직렬화) → 원본 읽기 → 워터마크 →
 * 랜덤 키로 copy 버킷 업로드 → head 검증 → ready 확정. 실패 시 행과 객체를 모두
 * 정리한다(고아 객체 방지). 재시도·중복 요청은 기존 사본을 재사용하고, ready 행의
 * 객체가 사라졌거나 오래된 generating 행은 정리 후 재생성한다.
 */
@Service
public class CopyService {

    private static final Logger log = LoggerFactory.getLogger(CopyService.class);

    private static final long WAIT_TIMEOUT_MS = 30_000;
    private static final long POLL_MS = 50;
    private static final long GENERATING_STALE_SEC = 60;
    /** 생성 파이프라인 재시도 한도 — retryable 분류 실패만 재시도한다. */
    private static final int MAX_GENERATION_ATTEMPTS = 2;
    private static final long RETRY_BACKOFF_MS = 150;

    /** 사본 업로드 후 검증 실패 — 재시도로 회복 가능한 upload 단계 오류. */
    private static class CopyVerificationException extends IllegalStateException {
        CopyVerificationException(String message) {
            super(message);
        }
    }

    private final S3Client s3;
    private final StorageProperties props;
    private final JdbcTemplate jdbc;
    private final WatermarkService watermark;
    private final Map<String, WatermarkService.Anchor> anchors;
    private final long waitTimeoutMs;
    private final long retryBackoffMs;

    public record Copy(long id, long orderItemId, String productId, int assetVersion,
            String objectKey, String checksum, String status, OffsetDateTime generatedAt) {}

    private record Ctx(long orderItemId, String productId, String originalKey,
            int assetVersion, LocalDate purchasedAt) {}

    @org.springframework.beans.factory.annotation.Autowired
    public CopyService(S3Client s3, StorageProperties props, JdbcTemplate jdbc,
            WatermarkService watermark) {
        this(s3, props, jdbc, watermark, WAIT_TIMEOUT_MS);
    }

    CopyService(S3Client s3, StorageProperties props, JdbcTemplate jdbc,
            WatermarkService watermark, long waitTimeoutMs) {
        this(s3, props, jdbc, watermark, waitTimeoutMs, RETRY_BACKOFF_MS);
    }

    CopyService(S3Client s3, StorageProperties props, JdbcTemplate jdbc,
            WatermarkService watermark, long waitTimeoutMs,
            long retryBackoffMs) {
        this.s3 = s3;
        this.props = props;
        this.jdbc = jdbc;
        this.watermark = watermark;
        this.waitTimeoutMs = waitTimeoutMs;
        this.retryBackoffMs = retryBackoffMs;
        this.anchors = buildAnchorIndex();
    }

    private static Map<String, WatermarkService.Anchor> buildAnchorIndex() {
        var map = new java.util.HashMap<String, WatermarkService.Anchor>();
        for (var e : SampleManifest.load().entries()) {
            map.put(e.productId(), "footer-right".equals(e.watermarkAnchor())
                    ? WatermarkService.Anchor.FOOTER_RIGHT
                    : WatermarkService.Anchor.FOOTER_CENTER);
        }
        return map;
    }

    /** 주문 항목별 불투명 추적 ID — 결정적, 개인정보 없음, 같은 주문=같은 ID. */
    public static String traceIdFor(long orderItemId) {
        String hex = SeedService.sha256(
                ("order-item:" + orderItemId).getBytes(StandardCharsets.UTF_8));
        return "TRC-" + hex.substring(0, 12).toUpperCase();
    }

    /**
     * 사용 가능한 사본을 돌려준다. 없으면 생성한다. 같은 (orderItem, version)의
     * 동시 요청은 UNIQUE 제약으로 하나만 생성되고 나머지는 완료를 기다려 재사용한다.
     */
    public Copy getOrCreate(long orderItemId) {
        Ctx ctx = load(orderItemId);
        long deadline = System.currentTimeMillis() + waitTimeoutMs;
        while (true) {
            Copy existing = find(orderItemId, ctx.assetVersion());
            if (existing == null) {
                try {
                    return create(ctx);
                } catch (DuplicateKeyException e) {
                    sleep();
                    continue;
                } catch (RuntimeException e) {
                    // 우리 generating 행이 다른 작업의 stale 정리로 지워져
                    // commit이 실패할 수 있다 — 이미 만들어진 ready 사본이
                    // 있으면 실패 대신 그 사본을 반환해 단일 사본으로 수렴한다
                    Copy latest = find(orderItemId, ctx.assetVersion());
                    if (latest != null && "ready".equals(latest.status())
                            && usable(latest)) {
                        return latest;
                    }
                    throw e;
                }
            }
            switch (existing.status()) {
                case "ready" -> {
                    if (usable(existing)) {
                        return existing;
                    }
                    // 객체 미존재·체크섬 불일치 — 정리 후 재생성으로 복구
                    log.warn("사본 객체 사용 불가, 재생성: copy={}", existing.id());
                    deleteCopy(existing);
                }
                case "generating" -> {
                    if (isStale(existing)) {
                        log.warn("오래된 generating 행 정리: copy={}", existing.id());
                        deleteCopy(existing);
                        continue;
                    }
                    if (System.currentTimeMillis() > deadline) {
                        recordAttempt(orderItemId, new Failure(Stage.WAIT,
                                "GENERATING_TIMEOUT", true,
                                "다른 작업의 생성 완료 대기 시간 초과"));
                        throw new IllegalStateException(
                                "사본 생성 대기 시간 초과: order_item=" + orderItemId);
                    }
                    sleep();
                }
                default -> deleteCopy(existing); // failed 등
            }
        }
    }

    /**
     * 명시적 재생성 — 기존 사본(같은 최신 버전)을 객체까지 지우고 새로 만든다.
     * 진행 중인 generating은 완료/만료까지 기다려 직렬화한다.
     */
    public Copy regenerate(long orderItemId) {
        Ctx ctx = load(orderItemId);
        long deadline = System.currentTimeMillis() + waitTimeoutMs;
        while (true) {
            Copy existing = find(orderItemId, ctx.assetVersion());
            if (existing == null) {
                break;
            }
            if ("generating".equals(existing.status()) && !isStale(existing)) {
                if (System.currentTimeMillis() > deadline) {
                    recordAttempt(orderItemId, new Failure(Stage.WAIT,
                            "GENERATING_TIMEOUT", true,
                            "재생성 선행 작업 대기 시간 초과"));
                    throw new IllegalStateException(
                            "재생성 대기 시간 초과: order_item=" + orderItemId);
                }
                sleep();
                continue;
            }
            deleteCopy(existing);
            break;
        }
        return getOrCreate(orderItemId);
    }

    private record OrderRow(String productId, LocalDate purchasedAt) {}

    private Ctx load(long orderItemId) {
        OrderRow order;
        try {
            order = jdbc.queryForObject("""
                            SELECT oi.product_id, o.created_at FROM order_item oi
                            JOIN orders o ON o.id = oi.order_id WHERE oi.id = ?
                            """,
                    (rs, i) -> new OrderRow(rs.getString(1),
                            rs.getObject(2, OffsetDateTime.class).toLocalDate()),
                    orderItemId);
        } catch (EmptyResultDataAccessException e) {
            throw new NoSuchElementException("order_item 없음: " + orderItemId);
        }
        try {
            return jdbc.queryForObject("""
                            SELECT original_key, version FROM asset
                            WHERE product_id = ? ORDER BY version DESC LIMIT 1
                            """,
                    (rs, i) -> new Ctx(orderItemId, order.productId(),
                            rs.getString(1), rs.getInt(2), order.purchasedAt()),
                    order.productId());
        } catch (EmptyResultDataAccessException e) {
            throw new IllegalStateException("asset 없음: product=" + order.productId());
        }
    }

    private Copy find(long orderItemId, int assetVersion) {
        var rows = jdbc.query("""
                        SELECT id, order_item_id, product_id, asset_version,
                               object_key, checksum, status, generated_at
                        FROM watermarked_copy
                        WHERE order_item_id = ? AND asset_version = ?
                        """,
                (rs, i) -> new Copy(rs.getLong(1), rs.getLong(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5), rs.getString(6),
                        rs.getString(7), rs.getObject(8, OffsetDateTime.class)),
                orderItemId, assetVersion);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * M3-1: 실패 단계 — 파이프라인 위치를 추적해 오류 코드와 retryable 여부를
     * copy_attempt에 기록한다. retryable 실패는 MAX_GENERATION_ATTEMPTS까지
     * 같은 generating 행/객체 키로 재시도하고, 한도 소진이나 비재시도 실패 시
     * 행·객체를 정리하고 예외를 전파한다(호출자는 다음 요청에서 다시 생성 가능).
     */
    private enum Stage { FETCH, RENDER, UPLOAD, COMMIT, WAIT }

    private record Failure(Stage stage, String code, boolean retryable,
            String detail) {}

    private Copy create(Ctx ctx) {
        String key = "copies/" + UUID.randomUUID() + ".pdf";
        Long id = jdbc.queryForObject("""
                        INSERT INTO watermarked_copy
                            (order_item_id, product_id, asset_version, object_key,
                             checksum, status)
                        VALUES (?, ?, ?, ?, '', 'generating') RETURNING id
                        """,
                Long.class, ctx.orderItemId(), ctx.productId(), ctx.assetVersion(), key);
        for (int attempt = 1; ; attempt++) {
            // heartbeat — 재시도·긴 렌더 중에도 generated_at을 갱신해 살아 있는
            // 작업이 다른 요청의 stale 정리(60s)로 지워지지 않게 한다
            jdbc.update("UPDATE watermarked_copy SET generated_at = now() "
                    + "WHERE id = ? AND status = 'generating'", id);
            try {
                return runPipeline(ctx, id, key);
            } catch (RuntimeException | IOException e) {
                Failure f = classify(e);
                recordAttempt(ctx.orderItemId(), new Failure(f.stage(), f.code(),
                        f.retryable(), sanitizeDetail(f.detail(), ctx, key)));
                deleteObjectQuietly(key);
                if (!f.retryable() || attempt >= MAX_GENERATION_ATTEMPTS) {
                    deleteGeneratingRow(id, e);
                    Throwable t = e instanceof StageTaggedException st
                            ? st.getCause() : e;
                    if (t instanceof IOException io) {
                        throw new UncheckedIOException(io);
                    }
                    throw (RuntimeException) t;
                }
                log.warn("사본 생성 재시도({}/{}): stage={}, code={}, item={}",
                        attempt, MAX_GENERATION_ATTEMPTS, f.stage(), f.code(),
                        ctx.orderItemId());
                try {
                    Thread.sleep(retryBackoffMs);
                } catch (InterruptedException ie) {
                    // 재시도 대기 중단도 행을 정리한다 — 남으면 stale(60초)까지
                    // 후속 요청의 생성을 막는다
                    Thread.currentThread().interrupt();
                    deleteGeneratingRow(id, ie);
                    throw new IllegalStateException("사본 재시도 대기 중 인터럽트", ie);
                }
            }
        }
    }

    /** 원본 읽기 → 워터마크 → 업로드+검증 → ready 확정. 단계는 예외 분류에 쓰인다. */
    private Copy runPipeline(Ctx ctx, long id, String key) throws IOException {
        Stage stage = Stage.FETCH;
        try {
            byte[] original = s3.getObjectAsBytes(GetObjectRequest.builder()
                    .bucket(props.bucketOriginals()).key(ctx.originalKey()).build())
                    .asByteArray();
            stage = Stage.RENDER;
            byte[] stamped = watermark.apply(original, traceIdFor(ctx.orderItemId()),
                    ctx.purchasedAt(),
                    anchors.getOrDefault(ctx.productId(),
                            WatermarkService.Anchor.FOOTER_CENTER));
            String sha = SeedService.sha256(stamped);
            stage = Stage.UPLOAD;
            s3.putObject(PutObjectRequest.builder()
                            .bucket(props.bucketCopies()).key(key)
                            .contentType("application/pdf")
                            // wm-protected 마커: 권한 정책 없는 구버전 사본은
                            // usable() 검사에서 걸러져 재생성으로 수렴한다
                            .metadata(Map.of("sha256", sha,
                                    "wm-protected", "v1")).build(),
                    RequestBody.fromBytes(stamped));
            // 검증 성공 시에만 사용 가능 상태로 확정
            var head = s3.headObject(HeadObjectRequest.builder()
                    .bucket(props.bucketCopies()).key(key).build());
            String remote = head.metadata() != null ? head.metadata().get("sha256") : null;
            Long len = head.contentLength();
            if (!sha.equals(remote) || len == null || len != stamped.length) {
                throw new CopyVerificationException("사본 업로드 검증 실패: " + key);
            }
            stage = Stage.COMMIT;
            int updated = jdbc.update("""
                            UPDATE watermarked_copy SET status = 'ready', checksum = ?,
                                generated_at = now()
                            WHERE id = ? AND status = 'generating'
                            """, sha, id);
            if (updated != 1) {
                throw new IllegalStateException("사본 상태 확정 실패: copy=" + id);
            }
            return new Copy(id, ctx.orderItemId(), ctx.productId(), ctx.assetVersion(),
                    key, sha, "ready", OffsetDateTime.now());
        } catch (RuntimeException | IOException e) {
            throw new StageTaggedException(stage, e);
        }
    }

    /** 마지막으로 진입한 단계를 싣고 올라가는 래퍼. */
    private static class StageTaggedException extends RuntimeException {
        final Stage stage;

        StageTaggedException(Stage stage, Throwable cause) {
            super(cause);
            this.stage = stage;
        }
    }

    /** 예외를 단계와 유형으로 분류해 오류 코드·retryable 여부를 정한다. */
    private static Failure classify(Exception e) {
        Stage stage = e instanceof StageTaggedException t ? t.stage : Stage.COMMIT;
        Throwable cause = e instanceof StageTaggedException ? e.getCause() : e;
        String detail = cause.getMessage();
        return switch (stage) {
            case FETCH -> cause instanceof NoSuchKeyException || isS3NotFound(cause)
                    ? new Failure(stage, "ORIGINAL_MISSING", false, detail)
                    : new Failure(stage, "S3_ERROR", true, detail);
            case RENDER -> cause instanceof com.wishket.scoredemo.quality
                    .PdfInputGuard.PdfRejectedException
                    ? new Failure(stage, "PDF_REJECTED", false, detail)
                    : new Failure(stage, "RENDER_ERROR", false, detail);
            case UPLOAD -> cause instanceof CopyVerificationException
                    ? new Failure(stage, "COPY_VERIFY_FAILED", true, detail)
                    : new Failure(stage, "S3_ERROR", true, detail);
            case COMMIT -> cause instanceof DataAccessException
                    ? new Failure(stage, "DB_ERROR", true, detail)
                    : new Failure(stage, "COMMIT_ERROR", true, detail);
            case WAIT -> new Failure(stage, "GENERATING_TIMEOUT", true, detail);
        };
    }

    private static boolean isS3NotFound(Throwable t) {
        return t instanceof S3Exception s3e && s3e.statusCode() == 404;
    }

    private void recordAttempt(long orderItemId, Failure f) {
        try {
            jdbc.update("""
                            INSERT INTO copy_attempt(order_item_id, stage, code,
                                retryable, detail)
                            VALUES (?, ?, ?, ?, ?)
                            """,
                    orderItemId, f.stage().name().toLowerCase(), f.code(),
                    f.retryable(), f.detail());
        } catch (RuntimeException dbFail) {
            log.warn("copy_attempt 기록 실패(감사만 유실): item={}, code={}",
                    orderItemId, f.code());
        }
    }

    private void deleteGeneratingRow(long id, Exception e) {
        try {
            jdbc.update("DELETE FROM watermarked_copy "
                    + "WHERE id = ? AND status = 'generating'", id);
        } catch (RuntimeException dbFail) {
            e.addSuppressed(dbFail);
            log.warn("generating 행 정리 실패(stale 정리에 위임): copy={}", id);
        }
    }

    /** 감사 detail에서 스토리지 식별자(객체 키·버킷)를 제거하고 길이를 제한한다. */
    private String sanitizeDetail(String detail, Ctx ctx, String key) {
        if (detail == null) {
            return null;
        }
        String d = detail.replace(key, "<key>");
        if (ctx.originalKey() != null) {
            d = d.replace(ctx.originalKey(), "<key>");
        }
        d = d.replace(props.bucketCopies(), "<bucket>")
                .replace(props.bucketOriginals(), "<bucket>");
        return d.length() > 500 ? d.substring(0, 500) : d;
    }

    /** ready 행이 가리키는 객체가 실제로 존재하고 체크섬이 일치하는지 검증한다. */
    private boolean usable(Copy copy) {
        try {
            var head = s3.headObject(HeadObjectRequest.builder()
                    .bucket(props.bucketCopies()).key(copy.objectKey()).build());
            var meta = head.metadata();
            String remote = meta != null ? meta.get("sha256") : null;
            // 권한 정책(복사·추출·수정 차단)이 없는 구버전 사본은 재생성 대상
            boolean protectedCopy = meta != null
                    && "v1".equals(meta.get("wm-protected"));
            return copy.checksum().equals(remote) && protectedCopy;
        } catch (NoSuchKeyException e) {
            return false;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return false;
            }
            throw e;
        }
    }

    /** 행과 스토리지 객체를 함께 정리한다 — 어느 쪽만 남겨도 고아가 된다. */
    private void deleteCopy(Copy copy) {
        deleteObjectQuietly(copy.objectKey());
        deleteRow(copy.id());
    }

    private boolean isStale(Copy copy) {
        return copy.generatedAt() != null && copy.generatedAt()
                .isBefore(OffsetDateTime.now().minusSeconds(GENERATING_STALE_SEC));
    }

    private void deleteRow(long id) {
        jdbc.update("DELETE FROM watermarked_copy WHERE id = ?", id);
    }

    private void deleteObjectQuietly(String key) {
        try {
            s3.deleteObject(DeleteObjectRequest.builder()
                    .bucket(props.bucketCopies()).key(key).build());
        } catch (RuntimeException e) {
            // 수동 정리에 실제 키가 필요하므로 운영 로그에만 남긴다 —
            // 키는 응답·사용자 표면에 노출되지 않고, 키만으로 접근은 불가하다
            log.warn("고아 사본 객체 정리 실패(수동 정리 대상): {}", key);
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("사본 대기 중 인터럽트", e);
        }
    }
}
