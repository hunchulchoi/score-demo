package com.wishket.scoredemo.seed;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.wishket.scoredemo.storage.StorageProperties;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * manifest에 선언된 합성 악보 원본을 private originals 버킷에 업로드하고
 * asset 레코드와 매핑한다. 반복 실행해도 중복 객체·레코드가 생기지 않는다.
 * 기존 객체·레코드가 manifest와 다른 내용을 가리키면 조용히 넘어가지 않고 실패한다.
 */
@Service
@ConditionalOnProperty(name = "score.seed.enabled", havingValue = "true")
public class SeedService {

    private static final Logger log = LoggerFactory.getLogger(SeedService.class);
    private static final String META_SHA256 = "sha256";

    private final S3Client s3;
    private final StorageProperties props;
    private final JdbcTemplate jdbc;
    private final SampleManifest manifest;
    private final PathMatchingResourcePatternResolver resolver =
            new PathMatchingResourcePatternResolver();

    public record SeedResult(int uploaded, int assetsInserted, int skipped) {}

    @Autowired
    public SeedService(S3Client s3, StorageProperties props, JdbcTemplate jdbc) {
        this(s3, props, jdbc, SampleManifest.load());
    }

    SeedService(S3Client s3, StorageProperties props, JdbcTemplate jdbc,
                SampleManifest manifest) {
        this.s3 = s3;
        this.props = props;
        this.jdbc = jdbc;
        this.manifest = manifest;
    }

    public int manifestSize() {
        return manifest.entries().size();
    }

    public SeedResult run() {
        int uploaded = 0;
        int inserted = 0;
        int skipped = 0;
        for (var e : manifest.entries()) {
            byte[] bytes = readSample(e.file());
            String sha = sha256(bytes);
            if (!sha.equals(e.sha256())) {
                throw new IllegalStateException(
                        "manifest 불일치: " + e.file() + " sha256 " + sha);
            }
            String remoteSha = remoteSha256(e.objectKey());
            if (remoteSha != null) {
                if (!sha.equals(remoteSha)) {
                    throw new IllegalStateException(
                            "기존 객체 체크섬 불일치: " + e.objectKey());
                }
                skipped++;
            } else {
                s3.putObject(PutObjectRequest.builder()
                                .bucket(props.bucketOriginals())
                                .key(e.objectKey())
                                .contentType("application/pdf")
                                .metadata(Map.of(META_SHA256, sha))
                                .build(),
                        RequestBody.fromBytes(bytes));
                uploaded++;
            }
            inserted += upsertAsset(e, sha);
        }
        log.info("seed 완료: 업로드 {}, 스킵 {}, asset 신규 {}", uploaded, skipped, inserted);
        return new SeedResult(uploaded, inserted, skipped);
    }

    /** 존재하면 객체의 sha256 메타데이터(없으면 빈 문자열), 없으면 null. */
    private String remoteSha256(String key) {
        try {
            var head = s3.headObject(HeadObjectRequest.builder()
                    .bucket(props.bucketOriginals()).key(key).build());
            String sha = head.metadata() != null ? head.metadata().get(META_SHA256) : null;
            return sha != null ? sha : "";
        } catch (NoSuchKeyException e) {
            return null;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return null;
            }
            throw e;
        }
    }

    private int upsertAsset(SampleManifest.Entry e, String sha) {
        int inserted = jdbc.update(
                "INSERT INTO asset(product_id, original_key, version, checksum) "
                        + "VALUES (?, ?, ?, ?) ON CONFLICT (product_id, version) DO NOTHING",
                e.productId(), e.objectKey(), e.version(), sha);
        if (inserted == 0) {
            var existing = jdbc.queryForMap(
                    "SELECT original_key, checksum FROM asset "
                            + "WHERE product_id = ? AND version = ?",
                    e.productId(), e.version());
            if (!e.objectKey().equals(existing.get("original_key"))
                    || !sha.equals(existing.get("checksum"))) {
                throw new IllegalStateException(
                        "기존 asset 레코드 불일치: " + e.productId() + " v" + e.version());
            }
        }
        return inserted;
    }

    private byte[] readSample(String file) {
        try (InputStream in = resolver.getResource("classpath:samples/" + file)
                .getInputStream()) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("샘플 읽기 실패: " + file, e);
        }
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
