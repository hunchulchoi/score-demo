package com.wishket.scoredemo.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "score.storage")
public record StorageProperties(
        String endpoint,
        String region,
        String accessKey,
        String secretKey,
        String bucketOriginals,
        String bucketCopies,
        boolean forcePathStyle
) {
}
