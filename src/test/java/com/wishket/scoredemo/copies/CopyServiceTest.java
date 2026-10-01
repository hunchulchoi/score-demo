package com.wishket.scoredemo.copies;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.wishket.scoredemo.seed.SampleManifest;
import com.wishket.scoredemo.seed.SeedService;
import com.wishket.scoredemo.storage.StorageProperties;
import com.wishket.scoredemo.watermark.WatermarkService;

import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * M1-2: orderItem × asset.version 키의 사본 생성·저장·재사용.
 * 동시성, 업로드 중단, 버전 변경, 객체 미존재 복구를 검증한다.
 */
@Testcontainers(disabledWithoutDocker = true)
class CopyServiceTest {

    private static final String ORIGINALS = "score-demo-originals";
    private static final String COPIES = "score-demo-copies";

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate jdbc;
    static final AtomicInteger seq = new AtomicInteger();

    /** 가짜 S3: "bucket/key" → 바이트+사용자 메타데이터(sha256 등) */
    S3Client s3 = mock(S3Client.class);
    Map<String, byte[]> objects;
    Map<String, Map<String, String>> metas;

    CopyService service;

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
        jdbc.update("DELETE FROM asset");

        objects = new ConcurrentHashMap<>();
        metas = new ConcurrentHashMap<>();

        when(s3.getObjectAsBytes(any(GetObjectRequest.class))).thenAnswer(inv -> {
            var req = (GetObjectRequest) inv.getArgument(0);
            byte[] bytes = objects.get(req.bucket() + "/" + req.key());
            if (bytes == null) {
                throw NoSuchKeyException.builder().build();
            }
            return ResponseBytes.fromByteArray(
                    GetObjectResponse.builder().build(), bytes);
        });
        stubNormalPutObject();
        when(s3.headObject(any(HeadObjectRequest.class))).thenAnswer(inv -> {
            var req = (HeadObjectRequest) inv.getArgument(0);
            String k = req.bucket() + "/" + req.key();
            if (!objects.containsKey(k)) {
                throw NoSuchKeyException.builder().build();
            }
            return HeadObjectResponse.builder()
                    .contentLength((long) objects.get(k).length)
                    .metadata(metas.getOrDefault(k, Map.of())).build();
        });
        when(s3.deleteObject(any(DeleteObjectRequest.class))).thenAnswer(inv -> {
            var req = (DeleteObjectRequest) inv.getArgument(0);
            objects.remove(req.bucket() + "/" + req.key());
            metas.remove(req.bucket() + "/" + req.key());
            return null;
        });

        service = new CopyService(s3, props(), jdbc, new WatermarkService());
    }

    /** 정상 putObject 스텁 — 실패 주입 후 같은 orderItem 재시도 검증용으로 재호출 가능 */
    private void stubNormalPutObject() {
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenAnswer(inv -> {
                    var req = (PutObjectRequest) inv.getArgument(0);
                    var body = (RequestBody) inv.getArgument(1);
                    try {
                        objects.put(req.bucket() + "/" + req.key(),
                                body.contentStreamProvider().newStream().readAllBytes());
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    metas.put(req.bucket() + "/" + req.key(),
                            new java.util.HashMap<>(req.metadata()));
                    return PutObjectResponse.builder().build();
                });
    }

    private static StorageProperties props() {
        return new StorageProperties("http://localhost:9000", "us-east-1", "k", "s",
                ORIGINALS, COPIES, true);
    }

    private static byte[] sample(String file) {
        try {
            return new PathMatchingResourcePatternResolver()
                    .getResource("classpath:samples/" + file).getInputStream().readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 샘플 상품 하나를 주문+자산으로 심고 order_item id를 돌려준다. */
    private long seedOrderItem(String productId, String file) {
        return seedOrderItemWithBytes(productId, "originals/" + file, sample(file));
    }

    /** 임의 바이트를 원본으로 하는 주문+자산을 심는다(손상 입력 시나리오용). */
    private long seedOrderItemWithBytes(String productId, String objectKey, byte[] pdf) {
        objects.put(ORIGINALS + "/" + objectKey, pdf);
        metas.put(ORIGINALS + "/" + objectKey,
                Map.of("sha256", SeedService.sha256(pdf)));
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                        + "VALUES (?, ?, 1, ?)",
                productId, objectKey, SeedService.sha256(pdf));
        long orderId = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES (?, 'paid') RETURNING id",
                Long.class, "buyer-" + seq.incrementAndGet());
        long itemId = jdbc.queryForObject(
                "INSERT INTO order_item(order_id, product_id) VALUES (?, ?) RETURNING id",
                Long.class, orderId, productId);
        jdbc.update("INSERT INTO entitlement(order_item_id, status, max_downloads) "
                + "VALUES (?, 'active', 5)", itemId);
        return itemId;
    }

    private static String textOf(byte[] pdf) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(doc);
        }
    }

    static Stream<String> allSamples() {
        return SampleManifest.load().entries().stream().map(SampleManifest.Entry::file);
    }

    @Test
    void createsReadyCopyWithRandomKeyAndWatermark() throws IOException {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");

        CopyService.Copy copy = service.getOrCreate(itemId);

        assertThat(copy.status()).isEqualTo("ready");
        assertThat(copy.objectKey()).startsWith("copies/")
                .doesNotContain("buyer").doesNotContain("prod-");
        byte[] stored = objects.get(COPIES + "/" + copy.objectKey());
        assertThat(stored).isNotNull();
        assertThat(copy.checksum()).isEqualTo(SeedService.sha256(stored));
        assertThat(textOf(stored))
                .contains(CopyService.traceIdFor(itemId))
                .doesNotContain("buyer-");
    }

    @Test
    void sameOrderItemReusesExistingCopy() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");

        CopyService.Copy first = service.getOrCreate(itemId);
        CopyService.Copy second = service.getOrCreate(itemId);

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.objectKey()).isEqualTo(first.objectKey());
        assertThat(objects.keySet().stream()
                .filter(k -> k.startsWith(COPIES)).count()).isEqualTo(1);
    }

    @Test
    void readyCopyWithoutProtectionMarkerIsRegenerated() throws IOException {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        CopyService.Copy first = service.getOrCreate(itemId);
        String firstKey = COPIES + "/" + first.objectKey();
        // 구버전 사본 시뮬레이션 — 권한 정책 마커만 없는 정상 체크섬 객체
        metas.put(firstKey,
                Map.of("sha256", metas.get(firstKey).get("sha256")));

        CopyService.Copy next = service.getOrCreate(itemId);

        assertThat(next.objectKey()).isNotEqualTo(first.objectKey());
        assertThat(objects.get(firstKey)).as("구 사본 객체 정리").isNull();
        assertThat(metas.get(COPIES + "/" + next.objectKey()))
                .containsEntry("wm-protected", "v1");
        // 재생성 사본도 권한 정책이 실제로 걸려 있다
        try (PDDocument doc = Loader.loadPDF(
                objects.get(COPIES + "/" + next.objectKey()))) {
            assertThat(doc.isEncrypted()).isTrue();
            assertThat(doc.getCurrentAccessPermission().canExtractContent())
                    .isFalse();
        }
    }

    @Test
    void concurrentRequestsProduceExactlyOneCopy() throws Exception {
        long itemId = seedOrderItem("prod-score-002", "sonata-multi.pdf");
        int n = 8;
        var pool = Executors.newFixedThreadPool(n);
        var start = new CountDownLatch(1);
        var results = new java.util.concurrent.ConcurrentLinkedQueue<CopyService.Copy>();
        var errors = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
        for (int i = 0; i < n; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    results.add(service.getOrCreate(itemId));
                } catch (Throwable t) {
                    errors.add(t);
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        assertThat(errors).isEmpty();
        assertThat(results).hasSize(n);
        assertThat(results.stream().map(CopyService.Copy::id).distinct().count()).isEqualTo(1);
        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM watermarked_copy WHERE order_item_id = ?",
                Integer.class, itemId);
        assertThat(rows).isEqualTo(1);
        assertThat(objects.keySet().stream()
                .filter(k -> k.startsWith(COPIES)).count()).isEqualTo(1);
    }

    @Test
    void newAssetVersionCreatesDistinctCopyWithoutOverwriting() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        CopyService.Copy v1 = service.getOrCreate(itemId);

        byte[] v2pdf = sample("letter-size.pdf");
        String v2Key = "originals/etude-single-v2.pdf";
        objects.put(ORIGINALS + "/" + v2Key, v2pdf);
        metas.put(ORIGINALS + "/" + v2Key,
                Map.of("sha256", SeedService.sha256(v2pdf)));
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                + "VALUES ('prod-score-001', ?, 2, ?)", v2Key, SeedService.sha256(v2pdf));

        CopyService.Copy v2 = service.getOrCreate(itemId);

        assertThat(v2.id()).isNotEqualTo(v1.id());
        assertThat(v2.assetVersion()).isEqualTo(2);
        assertThat(v2.objectKey()).isNotEqualTo(v1.objectKey());
        // 이전 사본은 덮어쓰지 않고 남아 있다
        assertThat(objects.get(COPIES + "/" + v1.objectKey())).isNotNull();
        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM watermarked_copy WHERE order_item_id = ?",
                Integer.class, itemId);
        assertThat(rows).isEqualTo(2);
    }

    @Test
    void uploadFailureCleansUpRowAndObjectAndRetrySucceeds() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(new RuntimeException("simulated upload failure"));

        assertThatThrownBy(() -> service.getOrCreate(itemId))
                .hasMessageContaining("upload failure");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM watermarked_copy",
                Integer.class)).isZero();
        assertThat(objects.keySet().stream().filter(k -> k.startsWith(COPIES)).count())
                .isZero();

        // 같은 orderItem 재시도 → 사본 정상 생성
        stubNormalPutObject();
        assertThat(service.getOrCreate(itemId).status()).isEqualTo("ready");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM watermarked_copy WHERE order_item_id = ?",
                Integer.class, itemId)).isEqualTo(1);
    }

    @Test
    void verificationFailureDeletesOrphanObject() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        // putObject는 성공하지만 head 검증이 불일치하도록 메타데이터를 오염
        when(s3.headObject(any(HeadObjectRequest.class))).thenAnswer(inv -> {
            var req = (HeadObjectRequest) inv.getArgument(0);
            String k = req.bucket() + "/" + req.key();
            if (!objects.containsKey(k)) {
                throw NoSuchKeyException.builder().build();
            }
            return HeadObjectResponse.builder()
                    .metadata(Map.of("sha256", "tampered")).build();
        });

        assertThatThrownBy(() -> service.getOrCreate(itemId))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM watermarked_copy",
                Integer.class)).isZero();
        assertThat(objects.keySet().stream().filter(k -> k.startsWith(COPIES)).count())
                .isZero();
        // M3-1: 업로드 검증 실패는 retryable로 기록되고 detail에 객체 키가 남지 않는다
        var rows = attempts(itemId);
        assertThat(rows).hasSize(2).allSatisfy(r -> {
            assertThat(r.get("stage")).isEqualTo("upload");
            assertThat(r.get("code")).isEqualTo("COPY_VERIFY_FAILED");
            assertThat(r.get("retryable")).isEqualTo(true);
            assertThat((String) r.get("detail")).doesNotContain("copies/")
                    .doesNotContain(COPIES);
        });
    }

    @Test
    void missingObjectIsRegenerated() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        CopyService.Copy first = service.getOrCreate(itemId);
        // 사본 객체가 스토리지에서 사라진 상황
        objects.remove(COPIES + "/" + first.objectKey());

        CopyService.Copy recovered = service.getOrCreate(itemId);

        assertThat(recovered.status()).isEqualTo("ready");
        assertThat(recovered.id()).isNotEqualTo(first.id());
        assertThat(objects.get(COPIES + "/" + recovered.objectKey())).isNotNull();
        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM watermarked_copy WHERE order_item_id = ?",
                Integer.class, itemId);
        assertThat(rows).isEqualTo(1);
    }

    @Test
    void readyRowWithCorruptObjectIsRegenerated() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        CopyService.Copy first = service.getOrCreate(itemId);
        // 객체는 있지만 체크섬이 다른 상태(교체/손상)
        objects.put(COPIES + "/" + first.objectKey(), "corrupted".getBytes());
        metas.put(COPIES + "/" + first.objectKey(),
                Map.of("sha256", "deadbeef", "wm-protected", "v1"));

        CopyService.Copy recovered = service.getOrCreate(itemId);

        assertThat(recovered.id()).isNotEqualTo(first.id());
        assertThat(recovered.objectKey()).isNotEqualTo(first.objectKey());
        assertThat(objects.get(COPIES + "/" + recovered.objectKey())).isNotNull();
        // 오염된 객체 키는 정리됐다
        assertThat(objects).doesNotContainKey(COPIES + "/" + first.objectKey());
    }

    @Test
    void staleGeneratingRowIsReclaimed() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        // 2분 전부터 generating인 채 방치된 행 + 잔여 객체
        String staleKey = "copies/stale-" + java.util.UUID.randomUUID() + ".pdf";
        objects.put(COPIES + "/" + staleKey, "partial".getBytes());
        jdbc.update("""
                INSERT INTO watermarked_copy(order_item_id, product_id, asset_version,
                    object_key, checksum, status, generated_at)
                VALUES (?, 'prod-score-001', 1, ?, '', 'generating', now() - interval '120 seconds')
                """, itemId, staleKey);

        CopyService.Copy copy = service.getOrCreate(itemId);

        assertThat(copy.status()).isEqualTo("ready");
        assertThat(copy.objectKey()).isNotEqualTo(staleKey);
        assertThat(objects).doesNotContainKey(COPIES + "/" + staleKey);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM watermarked_copy WHERE order_item_id = ?",
                Integer.class, itemId)).isEqualTo(1);
    }

    @Test
    void explicitRegenerateReplacesCopyAndRemovesOldObject() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        CopyService.Copy first = service.getOrCreate(itemId);

        CopyService.Copy regen = service.regenerate(itemId);

        assertThat(regen.id()).isNotEqualTo(first.id());
        assertThat(regen.objectKey()).isNotEqualTo(first.objectKey());
        assertThat(objects).doesNotContainKey(COPIES + "/" + first.objectKey());
        assertThat(objects).containsKey(COPIES + "/" + regen.objectKey());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM watermarked_copy WHERE order_item_id = ?",
                Integer.class, itemId)).isEqualTo(1);
    }

    @Test
    void unknownOrderItemFails() {
        assertThatThrownBy(() -> service.getOrCreate(999_999L))
                .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void orderItemWithoutAssetFails() {
        long orderId = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES ('buyer-x', 'paid') RETURNING id",
                Long.class);
        long itemId = jdbc.queryForObject(
                "INSERT INTO order_item(order_id, product_id) VALUES (?, 'prod-none') RETURNING id",
                Long.class, orderId);
        assertThatThrownBy(() -> service.getOrCreate(itemId))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void differentOrderItemsGetDifferentTraceIds() throws IOException {
        long a = seedOrderItem("prod-score-001", "etude-single.pdf");
        long b = seedOrderItem("prod-score-002", "sonata-multi.pdf");

        CopyService.Copy ca = service.getOrCreate(a);
        CopyService.Copy cb = service.getOrCreate(b);

        String ta = CopyService.traceIdFor(a);
        String tb = CopyService.traceIdFor(b);
        assertThat(ta).isNotEqualTo(tb);
        assertThat(textOf(objects.get(COPIES + "/" + ca.objectKey())))
                .contains(ta).doesNotContain(tb);
        assertThat(textOf(objects.get(COPIES + "/" + cb.objectKey())))
                .contains(tb).doesNotContain(ta);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allSamples")
    void everySampleProducesValidCopy(String file) throws IOException {
        long itemId = seedOrderItem("prod-" + file, file);
        CopyService.Copy copy = service.getOrCreate(itemId);
        byte[] stored = objects.get(COPIES + "/" + copy.objectKey());
        try (PDDocument doc = Loader.loadPDF(stored)) {
            var stripper = new PDFTextStripper();
            for (int p = 1; p <= doc.getNumberOfPages(); p++) {
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                assertThat(stripper.getText(doc)).contains(CopyService.traceIdFor(itemId));
            }
        }
    }

    // --- M3-1: 실패 분류·기록·제한된 재시도 ---

    private List<Map<String, Object>> attempts(long itemId) {
        return jdbc.queryForList(
                "SELECT stage, code, retryable, detail FROM copy_attempt "
                        + "WHERE order_item_id = ? ORDER BY id", itemId);
    }

    @Test
    void s3UploadFailureRecordedAsRetryableAndBounded() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(S3Exception.builder().statusCode(503).build());

        assertThatThrownBy(() -> service.getOrCreate(itemId))
                .isInstanceOf(S3Exception.class);

        var rows = attempts(itemId);
        // 제한된 재시도(최대 2회) — 두 번 모두 실패로 기록
        assertThat(rows).hasSize(2).allSatisfy(r -> {
            assertThat(r.get("stage")).isEqualTo("upload");
            assertThat(r.get("code")).isEqualTo("S3_ERROR");
            assertThat(r.get("retryable")).isEqualTo(true);
        });
        // 행·객체 모두 정리됨
        assertThat(jdbc.queryForObject("SELECT count(*) FROM watermarked_copy",
                Integer.class)).isZero();
        assertThat(objects.keySet().stream().filter(k -> k.startsWith(COPIES)).count())
                .isZero();
        // 생성 실패는 entitlement·다운로드 카운트를 건드리지 않는다
        assertThat(jdbc.queryForObject(
                "SELECT download_count FROM entitlement WHERE order_item_id = ?",
                Integer.class, itemId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT status FROM entitlement WHERE order_item_id = ?",
                String.class, itemId)).isEqualTo("active");

        // 스토리지 복구 후 재시도 → 정상 사본 생성(깨진 사본 미전달)
        stubNormalPutObject();
        assertThat(service.getOrCreate(itemId).status()).isEqualTo("ready");
    }

    @Test
    void retryableFailureSucceedsOnSecondAttempt() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        var calls = new AtomicInteger();
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenAnswer(inv -> {
                    if (calls.incrementAndGet() == 1) {
                        throw S3Exception.builder().statusCode(503).build();
                    }
                    var req = (PutObjectRequest) inv.getArgument(0);
                    var body = (RequestBody) inv.getArgument(1);
                    objects.put(req.bucket() + "/" + req.key(),
                            body.contentStreamProvider().newStream().readAllBytes());
                    metas.put(req.bucket() + "/" + req.key(),
                            new java.util.HashMap<>(req.metadata()));
                    return PutObjectResponse.builder().build();
                });

        CopyService.Copy copy = service.getOrCreate(itemId);

        assertThat(copy.status()).isEqualTo("ready");
        var rows = attempts(itemId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("stage")).isEqualTo("upload");
        assertThat(objects.get(COPIES + "/" + copy.objectKey())).isNotNull();
    }

    @Test
    void corruptedOriginalRecordedAsNonRetryableRenderFailure() {
        long itemId = seedOrderItemWithBytes("prod-bad", "originals/bad.pdf",
                "%PDF-broken%%%%".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertThatThrownBy(() -> service.getOrCreate(itemId))
                .isInstanceOf(UncheckedIOException.class);

        var rows = attempts(itemId);
        // 결정적 입력 실패 — 재시도 없이 1회만 기록
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("stage")).isEqualTo("render");
        assertThat(rows.get(0).get("code")).isIn("PDF_REJECTED", "RENDER_ERROR");
        assertThat(rows.get(0).get("retryable")).isEqualTo(false);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM watermarked_copy",
                Integer.class)).isZero();
        assertThat(objects.keySet().stream().filter(k -> k.startsWith(COPIES)).count())
                .isZero();
    }

    @Test
    void missingOriginalRecordedAsNonRetryableFetchFailure() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        objects.remove(ORIGINALS + "/originals/etude-single.pdf"); // 원본 분실

        assertThatThrownBy(() -> service.getOrCreate(itemId))
                .isInstanceOf(NoSuchKeyException.class);

        var rows = attempts(itemId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("stage")).isEqualTo("fetch");
        assertThat(rows.get(0).get("code")).isEqualTo("ORIGINAL_MISSING");
        assertThat(rows.get(0).get("retryable")).isEqualTo(false);
    }

    @Test
    void dbCommitFailureRecordedAndRecoveredOnRetry() throws IOException {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        JdbcTemplate spyJdbc = spy(jdbc);
        // 첫 번째 ready 확정 UPDATE만 실패시키고 이후는 정상 동작
        var failOnce = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(inv -> {
            if (((String) inv.getArgument(0))
                    .startsWith("UPDATE watermarked_copy SET status")
                    && failOnce.getAndSet(false)) {
                throw new DataAccessResourceFailureException("commit boom");
            }
            return inv.callRealMethod();
        }).when(spyJdbc).update(any(String.class), any(Object[].class));
        service = new CopyService(s3, props(), spyJdbc, new WatermarkService());

        CopyService.Copy copy = service.getOrCreate(itemId);

        assertThat(copy.status()).isEqualTo("ready");
        var rows = attempts(itemId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("stage")).isEqualTo("commit");
        assertThat(rows.get(0).get("code")).isEqualTo("DB_ERROR");
        assertThat(rows.get(0).get("retryable")).isEqualTo(true);
        // 최종 상태는 사본 하나 + 유효 객체 하나
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM watermarked_copy WHERE order_item_id = ?",
                Integer.class, itemId)).isEqualTo(1);
        assertThat(objects.keySet().stream().filter(k -> k.startsWith(COPIES)).count())
                .isEqualTo(1);
    }

    @Test
    void dbCommitExhaustionCleansUpAndPropagates() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        JdbcTemplate spyJdbc = spy(jdbc);
        doAnswer(inv -> {
            if (((String) inv.getArgument(0))
                    .startsWith("UPDATE watermarked_copy SET status")) {
                throw new DataAccessResourceFailureException("commit boom");
            }
            return inv.callRealMethod();
        }).when(spyJdbc).update(any(String.class), any(Object[].class));
        service = new CopyService(s3, props(), spyJdbc, new WatermarkService());

        assertThatThrownBy(() -> service.getOrCreate(itemId))
                .isInstanceOf(DataAccessResourceFailureException.class);

        // 재시도 한도 소진: 시도 횟수만큼 기록되고 행·객체는 정리된다
        assertThat(attempts(itemId)).hasSize(2).allSatisfy(r -> {
            assertThat(r.get("stage")).isEqualTo("commit");
            assertThat(r.get("code")).isEqualTo("DB_ERROR");
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM watermarked_copy",
                Integer.class)).isZero();
        assertThat(objects.keySet().stream().filter(k -> k.startsWith(COPIES)).count())
                .isZero();
    }

    @Test
    void generatingWaitTimeoutRecorded() {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        // 진행 중(비-stale)인 generating 행이 선점된 상태
        jdbc.update("""
                INSERT INTO watermarked_copy(order_item_id, product_id, asset_version,
                    object_key, checksum, status, generated_at)
                VALUES (?, 'prod-score-001', 1, 'copies/in-flight.pdf', '', 'generating', now())
                """, itemId);
        // 짧은 대기 한도의 서비스로 타임아웃 경로를 검증
        service = new CopyService(s3, props(), jdbc, new WatermarkService(), 200);

        assertThatThrownBy(() -> service.getOrCreate(itemId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("시간 초과");

        var rows = attempts(itemId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("stage")).isEqualTo("wait");
        assertThat(rows.get(0).get("code")).isEqualTo("GENERATING_TIMEOUT");
        assertThat(rows.get(0).get("retryable")).isEqualTo(true);
    }

    @Test
    void interruptedRetryCleansUpGeneratingRow() throws Exception {
        long itemId = seedOrderItem("prod-score-001", "etude-single.pdf");
        // 긴 백오프로 인터럽트가 반드시 재시도 대기 구간에 걸리게 한다
        service = new CopyService(s3, props(), jdbc, new WatermarkService(),
                30_000, 30_000);
        var firstFailure = new CountDownLatch(1);
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenAnswer(inv -> {
                    firstFailure.countDown();
                    throw S3Exception.builder().statusCode(503).build();
                });

        var done = new CountDownLatch(1);
        var thrown = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread t = new Thread(() -> {
            try {
                service.getOrCreate(itemId);
            } catch (Throwable e) {
                thrown.set(e);
            } finally {
                done.countDown();
            }
        });
        t.start();
        assertThat(firstFailure.await(30, TimeUnit.SECONDS)).isTrue();
        t.interrupt(); // 30s 백오프 중에 걸린다 — 결정적
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        assertThat(thrown.get()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("인터럽트");

        // 인터럽트 경로에서도 generating 행·객체가 남지 않는다
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM watermarked_copy WHERE order_item_id = ?",
                Integer.class, itemId)).isZero();
        assertThat(objects.keySet().stream().filter(k -> k.startsWith(COPIES)).count())
                .isZero();

        // 다음 호출이 stale 대기 없이 즉시 재생성된다
        stubNormalPutObject();
        assertThat(service.getOrCreate(itemId).status()).isEqualTo("ready");
    }

    @Test
    void concurrentRetryAfterFailureConvergesToSingleCopy() throws Exception {
        long itemId = seedOrderItem("prod-score-002", "sonata-multi.pdf");
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(S3Exception.builder().statusCode(503).build());
        assertThatThrownBy(() -> service.getOrCreate(itemId))
                .isInstanceOf(S3Exception.class);

        // 복구 후 동시 재시도 → 사본 하나로 수렴
        stubNormalPutObject();
        int n = 4;
        var pool = Executors.newFixedThreadPool(n);
        var start = new CountDownLatch(1);
        var results = new java.util.concurrent.ConcurrentLinkedQueue<CopyService.Copy>();
        var errors = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
        for (int i = 0; i < n; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    results.add(service.getOrCreate(itemId));
                } catch (Throwable t) {
                    errors.add(t);
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        assertThat(errors).isEmpty();
        assertThat(results.stream().map(CopyService.Copy::id).distinct().count())
                .isEqualTo(1);
        assertThat(objects.keySet().stream().filter(k -> k.startsWith(COPIES)).count())
                .isEqualTo(1);
    }
}
