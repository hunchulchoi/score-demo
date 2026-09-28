package com.wishket.scoredemo.cafe24;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.wishket.scoredemo.seed.SampleManifest;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 공개 데모용 읽기 전용 현황. 토큰·몰 식별자·상품 번호·오류 원문은 내보내지 않는다. */
@RestController
public class Cafe24DemoController {

    private static final Set<String> SAMPLE_PRODUCT_IDS = SampleManifest.load()
            .entries().stream().map(SampleManifest.Entry::productId)
            .collect(Collectors.toUnmodifiableSet());

    private record ProductVersion(String productId, int assetVersion) {}

    private final Cafe24OAuthService oauth;
    private final Cafe24ProductService products;

    public Cafe24DemoController(Cafe24OAuthService oauth,
                                Cafe24ProductService products) {
        this.oauth = oauth;
        this.products = products;
    }

    @GetMapping("/api/demo/cafe24")
    public ResponseEntity<Map<String, Object>> overview() {
        boolean connected = Boolean.TRUE.equals(oauth.status().get("connected"));
        Map<ProductVersion, String> syncStatus = new HashMap<>();
        for (var mapping : products.mappings()) {
            syncStatus.put(new ProductVersion(
                            String.valueOf(mapping.get("productId")),
                            ((Number) mapping.get("assetVersion")).intValue()),
                    String.valueOf(mapping.get("status")));
        }
        List<Map<String, Object>> feed = products
                .feedFromAssets(3, SAMPLE_PRODUCT_IDS::contains).stream()
                .map(item -> Map.<String, Object>of(
                        "productId", item.productId(),
                        "name", item.name(),
                        "assetVersion", item.assetVersion(),
                        "syncStatus", syncStatus.getOrDefault(
                                new ProductVersion(item.productId(),
                                        item.assetVersion()), "not_synced")))
                .toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("connected", connected, "products", feed));
    }
}
