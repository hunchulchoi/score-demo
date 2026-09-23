package com.wishket.scoredemo.seed;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;

import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import tools.jackson.databind.ObjectMapper;

/** samples/manifest.json — 합성 악보 샘플의 기대 속성(sha256·페이지·회전·워터마크 앵커). */
public record SampleManifest(List<Entry> entries) {

    public record PageSpec(double width, double height, int rotation) {}

    public record Entry(
            String productId,
            String file,
            String objectKey,
            int version,
            String sha256,
            int pageCount,
            List<PageSpec> pages,
            String watermarkAnchor,
            String description) {}

    public static SampleManifest load() {
        var resolver = new PathMatchingResourcePatternResolver();
        try (InputStream in = resolver.getResource("classpath:samples/manifest.json")
                .getInputStream()) {
            return new SampleManifest(
                    List.of(new ObjectMapper().readValue(in, Entry[].class)));
        } catch (IOException e) {
            throw new UncheckedIOException("samples/manifest.json 로드 실패", e);
        }
    }
}
