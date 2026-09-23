package com.wishket.scoredemo.copies;

import java.util.Map;
import java.util.NoSuchElementException;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * M3-1: 사본 생성의 수동 재처리 경로(운영자 전용 — /api/admin/** 인가).
 * 실패로 정리된 항목이나 오래된 사본을 명시적으로 재생성한다.
 * 응답에 객체 키·버킷 등 스토리지 식별자는 포함하지 않는다.
 */
@RestController
public class AdminCopiesController {

    private final CopyService copies;
    private final JdbcTemplate jdbc;

    public AdminCopiesController(CopyService copies, JdbcTemplate jdbc) {
        this.copies = copies;
        this.jdbc = jdbc;
    }

    @PostMapping("/api/admin/copies/{orderItemId}/reprocess")
    public ResponseEntity<Map<String, Object>> reprocess(@PathVariable long orderItemId) {
        // 이번 호출이 남긴 실패 기록만 응답에 싣기 위해 시작 시각을 잡는다
        var since = java.time.OffsetDateTime.now();
        try {
            var copy = copies.regenerate(orderItemId);
            return ResponseEntity.ok(Map.of(
                    "orderItemId", copy.orderItemId(),
                    "productId", copy.productId(),
                    "assetVersion", copy.assetVersion(),
                    "status", copy.status()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("code", "ORDER_ITEM_NOT_FOUND"));
        } catch (RuntimeException e) {
            // 최근 실패 분류를 함께 돌려줘 운영자가 조치 방향을 알 수 있게 한다
            var body = new java.util.LinkedHashMap<String, Object>();
            body.put("code", "GENERATION_FAILED");
            var last = jdbc.queryForList(
                    "SELECT stage, code, retryable FROM copy_attempt "
                            + "WHERE order_item_id = ? AND created_at >= ? "
                            + "ORDER BY id DESC LIMIT 1",
                    orderItemId, java.sql.Timestamp.from(since.toInstant()));
            if (!last.isEmpty()) {
                var l = last.get(0);
                body.put("lastStage", l.get("stage"));
                body.put("lastCode", l.get("code"));
                body.put("retryable", l.get("retryable"));
            }
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(body);
        }
    }
}
