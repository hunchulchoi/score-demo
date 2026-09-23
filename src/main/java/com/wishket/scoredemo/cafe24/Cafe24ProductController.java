package com.wishket.scoredemo.cafe24;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * M4-2 합성 상품 카페24 동기화 엔드포인트 — OPERATOR 전용
 * (SecurityConfig의 /api/admin/cafe24/** 규칙).
 */
@RestController
public class Cafe24ProductController {

    private final Cafe24ProductService products;

    public Cafe24ProductController(Cafe24ProductService products) {
        this.products = products;
    }

    /** asset 테이블의 합성 상품 피드를 카페24에 멱등 등록·갱신한다. */
    @PostMapping("/api/admin/cafe24/products/sync")
    public Map<String, Object> sync(
            @RequestParam(defaultValue = "3") int limit) {
        return products.sync(products.feedFromAssets(limit));
    }

    /** 자체 외부키 ↔ 카페24 product_no 매핑 상태. */
    @GetMapping("/api/admin/cafe24/products")
    public Map<String, Object> list() {
        return Map.of("mappings", products.mappings());
    }

    /** 매핑된 상품 전부 정리 — DELETE 우선, 실패 시 비노출로 폴백. */
    @PostMapping("/api/admin/cafe24/products/cleanup")
    public Map<String, Object> cleanup() {
        return products.cleanup();
    }

    @ExceptionHandler(Cafe24OAuthException.class)
    public ResponseEntity<Map<String, Object>> onError(Cafe24OAuthException e) {
        HttpStatus st = switch (e.code()) {
            case "NOT_CONNECTED", "NOT_CONFIGURED" -> HttpStatus.BAD_REQUEST;
            case "REAUTH_REQUIRED" -> HttpStatus.CONFLICT;
            case "RATE_LIMITED" -> HttpStatus.TOO_MANY_REQUESTS;
            default -> HttpStatus.BAD_GATEWAY;
        };
        return ResponseEntity.status(st).body(Map.of("code", e.code()));
    }
}
