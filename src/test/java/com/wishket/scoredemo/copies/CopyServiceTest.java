package com.wishket.scoredemo.copies;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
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

    /** 가짜 S3: "bucket/key" → 바이트+sha256 메타데이터 */
    S3Client s3 = mock(S3Client.class);
    Map<String, byte[]> objects;
    Map<String, String> metas;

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
                    .metadata(Map.of("sha256", metas.getOrDefault(k, ""))).build();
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
                    metas.put(req.bucket() + "/" + req.key(), req.metadata().get("sha256"));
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
        byte[] pdf = sample(file);
        String objectKey = "originals/" + file;
        objects.put(ORIGINALS + "/" + objectKey, pdf);
        metas.put(ORIGINALS + "/" + objectKey, SeedService.sha256(pdf));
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
        metas.put(ORIGINALS + "/" + v2Key, SeedService.sha256(v2pdf));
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
        metas.put(COPIES + "/" + first.objectKey(), "deadbeef");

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
}
