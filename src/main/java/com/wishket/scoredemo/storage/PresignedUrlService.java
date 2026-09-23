package com.wishket.scoredemo.storage;

import java.time.Duration;
import java.time.Instant;

import org.springframework.stereotype.Service;

import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

/**
 * M2-4 선택 실험: 사본 객체의 짧은 presigned GET URL을 발급한다.
 *
 * <p><b>기본 다운로드 경로에서는 사용하지 않는다.</b> presigned URL은 발급
 * 순간 API 권한 게이트를 완전히 우회한다 — 만료 전에는 횟수 제한도, 환불 후
 * 회수도 적용되지 않는다. 남은 유효시간 동안 누구든 URL만으로 객체를 받을 수
 * 있으므로 이 서비스는 운영자 실험 엔드포인트에서만 호출된다.
 */
@Service
public class PresignedUrlService {

    public record Issued(String objectKey, String url, Instant expiresAt) {}

    private final S3Presigner presigner;
    private final String bucket;

    public PresignedUrlService(S3Presigner presigner, StorageProperties props) {
        this.presigner = presigner;
        this.bucket = props.bucketCopies();
    }

    /** copies 버킷 객체의 presigned GET URL을 ttl만큼 유효하게 발급한다. */
    public Issued presign(String objectKey, Duration ttl) {
        var request = GetObjectPresignRequest.builder()
                .signatureDuration(ttl)
                .getObjectRequest(GetObjectRequest.builder()
                        .bucket(bucket).key(objectKey).build())
                .build();
        var presigned = presigner.presignGetObject(request);
        return new Issued(objectKey, presigned.url().toString(),
                presigned.expiration());
    }
}
