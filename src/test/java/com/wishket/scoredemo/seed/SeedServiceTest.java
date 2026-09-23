package com.wishket.scoredemo.seed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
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

import com.wishket.scoredemo.storage.StorageProperties;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

/**
 * 시드 멱등성: 반복 실행해도 중복 객체 업로드·asset 레코드가 생기지 않는다.
 */
@Testcontainers(disabledWithoutDocker = true)
class SeedServiceTest {

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate jdbc;

    S3Client s3 = mock(S3Client.class);
    SeedService seed;

    @BeforeAll
    static void migrate() {
        var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        jdbc = new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).load().migrate();
    }

    /** 가짜 버킷: 키 → sha256 메타데이터. putObject로 넣은 키만 headObject 성공. */
    Map<String, String> objects;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM asset");
        seed = newSeed(SampleManifest.load());
        objects = new HashMap<>();
        when(s3.headObject(any(HeadObjectRequest.class))).thenAnswer(inv -> {
            String key = ((HeadObjectRequest) inv.getArgument(0)).key();
            if (!objects.containsKey(key)) {
                throw NoSuchKeyException.builder().build();
            }
            return HeadObjectResponse.builder()
                    .metadata(Map.of("sha256", objects.get(key))).build();
        });
        when(s3.putObject(any(PutObjectRequest.class),
                any(software.amazon.awssdk.core.sync.RequestBody.class)))
                .thenAnswer(inv -> {
                    var req = (PutObjectRequest) inv.getArgument(0);
                    objects.put(req.key(), req.metadata().get("sha256"));
                    return PutObjectResponse.builder().build();
                });
    }

    private SeedService newSeed(SampleManifest manifest) {
        var props = new StorageProperties(
                "http://localhost:9000", "us-east-1", "k", "s",
                "score-demo-originals", "score-demo-copies", true);
        return new SeedService(s3, props, jdbc, manifest);
    }

    private SampleManifest.Entry tamperedEntry(SampleManifest.Entry e, String sha) {
        return new SampleManifest.Entry(e.productId(), e.file(), e.objectKey(),
                e.version(), sha, e.pageCount(), e.pages(), e.watermarkAnchor(),
                e.description());
    }

    @Test
    void firstSeedUploadsAllObjectsAndAssets() {
        var result = seed.run();

        int expected = seed.manifestSize();
        assertThat(result.uploaded()).isEqualTo(expected);
        assertThat(result.assetsInserted()).isEqualTo(expected);
        assertThat(objects).hasSize(expected);
        Integer rows = jdbc.queryForObject("SELECT count(*) FROM asset", Integer.class);
        assertThat(rows).isEqualTo(expected);
    }

    @Test
    void reseedIsIdempotent() {
        seed.run();
        var second = seed.run();

        assertThat(second.uploaded()).isZero();
        assertThat(second.assetsInserted()).isZero();
        assertThat(second.skipped()).isEqualTo(seed.manifestSize());
        verify(s3, times(seed.manifestSize())).putObject(any(PutObjectRequest.class),
                any(software.amazon.awssdk.core.sync.RequestBody.class));
    }

    @Test
    void manifestChecksumMismatchAbortsBeforeAnyUpload() {
        var entries = new java.util.ArrayList<>(SampleManifest.load().entries());
        entries.set(0, tamperedEntry(entries.get(0), "deadbeef"));
        var badSeed = newSeed(new SampleManifest(List.copyOf(entries)));

        assertThatThrownBy(badSeed::run)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("manifest 불일치");
        verify(s3, never()).putObject(any(PutObjectRequest.class),
                any(software.amazon.awssdk.core.sync.RequestBody.class));
    }

    @Test
    void existingObjectWithDifferentChecksumFails() {
        var e = SampleManifest.load().entries().get(0);
        objects.put(e.objectKey(), "different-sha");

        assertThatThrownBy(seed::run)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("체크섬 불일치");
    }

    @Test
    void existingAssetWithDifferentMappingFails() {
        var e = SampleManifest.load().entries().get(0);
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                        + "VALUES (?, 'originals/other.pdf', ?, 'other-sha')",
                e.productId(), e.version());

        assertThatThrownBy(seed::run)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("asset 레코드 불일치");
    }

    @Test
    void objectOnlyExistsSkipsUploadButInsertsAsset() {
        var e = SampleManifest.load().entries().get(0);
        // 객체만 존재(레코드 없음) → 업로드 스킵, asset은 삽입
        objects.put(e.objectKey(), e.sha256());
        var single = newSeed(new SampleManifest(List.of(e)));

        var result = single.run();

        assertThat(result.uploaded()).isZero();
        assertThat(result.skipped()).isEqualTo(1);
        assertThat(result.assetsInserted()).isEqualTo(1);
    }

    @Test
    void putObjectFailurePropagatesAndLeavesPartialState() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(s3.putObject(any(PutObjectRequest.class),
                any(software.amazon.awssdk.core.sync.RequestBody.class)))
                .thenAnswer(inv -> {
                    if (calls.incrementAndGet() == 2) {
                        throw software.amazon.awssdk.services.s3.model.S3Exception.builder()
                                .statusCode(500).message("boom").build();
                    }
                    var req = (PutObjectRequest) inv.getArgument(0);
                    objects.put(req.key(), req.metadata().get("sha256"));
                    return PutObjectResponse.builder().build();
                });

        assertThatThrownBy(seed::run).isInstanceOf(
                software.amazon.awssdk.services.s3.model.S3Exception.class);
        assertThat(objects).hasSize(1);
        Integer rows = jdbc.queryForObject("SELECT count(*) FROM asset", Integer.class);
        assertThat(rows).isEqualTo(1);
    }

    @Test
    void headObjectNon404ErrorPropagates() {
        when(s3.headObject(any(HeadObjectRequest.class))).thenThrow(
                software.amazon.awssdk.services.s3.model.S3Exception.builder()
                        .statusCode(403).message("forbidden").build());

        assertThatThrownBy(seed::run).isInstanceOf(
                software.amazon.awssdk.services.s3.model.S3Exception.class);
    }

    @Test
    void missingSampleFileFails() {
        var e = SampleManifest.load().entries().get(0);
        var bad = new SeedService(s3, props(), jdbc, new SampleManifest(List.of(
                new SampleManifest.Entry(e.productId(), "no-such.pdf", e.objectKey(),
                        e.version(), e.sha256(), e.pageCount(), e.pages(),
                        e.watermarkAnchor(), e.description()))));

        assertThatThrownBy(bad::run)
                .isInstanceOf(java.io.UncheckedIOException.class);
    }

    private StorageProperties props() {
        return new StorageProperties(
                "http://localhost:9000", "us-east-1", "k", "s",
                "score-demo-originals", "score-demo-copies", true);
    }
}
