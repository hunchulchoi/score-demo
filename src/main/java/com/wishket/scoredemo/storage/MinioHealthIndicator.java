package com.wishket.scoredemo.storage;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;

@Component("minio")
public class MinioHealthIndicator implements HealthIndicator {

    private final S3Client s3Client;
    private final StorageProperties props;

    public MinioHealthIndicator(S3Client s3Client, StorageProperties props) {
        this.s3Client = s3Client;
        this.props = props;
    }

    @Override
    public Health health() {
        try {
            s3Client.headBucket(HeadBucketRequest.builder().bucket(props.bucketOriginals()).build());
            s3Client.headBucket(HeadBucketRequest.builder().bucket(props.bucketCopies()).build());
            return Health.up()
                    .withDetail("bucketOriginals", props.bucketOriginals())
                    .withDetail("bucketCopies", props.bucketCopies())
                    .build();
        } catch (Exception e) {
            return Health.down().withDetail("error", e.getClass().getSimpleName()).build();
        }
    }
}
