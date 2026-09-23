package com.wishket.scoredemo.downloads;

import java.time.Duration;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.wishket.scoredemo.storage.PresignedUrlService;

/**
 * M2-4 선택 실험 엔드포인트 — 운영자 전용({@code /api/admin/**}) +
 * {@code score.experiments.enabled=true}일 때만 활성.
 * ready 사본의 짧은 presigned URL을 발급해 재사용·만료·회수 한계를 측정한다.
 * 발급된 URL은 세션 밖에서도 동작하므로 paid + active entitlement + ready 사본
 * 인 주문에만 발급한다 — 구매자 다운로드 경로에서는 절대 사용하지 않는다.
 */
@RestController
@ConditionalOnProperty(prefix = "score.experiments", name = "enabled",
        havingValue = "true")
public class AdminPresignController {

    private static final long MIN_TTL_SEC = 1;
    private static final long MAX_TTL_SEC = 3600;

    private final JdbcTemplate jdbc;
    private final PresignedUrlService presigns;

    public AdminPresignController(JdbcTemplate jdbc, PresignedUrlService presigns) {
        this.jdbc = jdbc;
        this.presigns = presigns;
    }

    public record PresignRequest(Long orderItemId, Long ttlSeconds) {}

    @PostMapping("/api/admin/experiments/presign")
    public ResponseEntity<Map<String, Object>> presign(
            @RequestBody PresignRequest req) {
        if (req == null || req.orderItemId() == null) {
            return ResponseEntity.badRequest()
                    .body(Map.of("code", "ORDER_ITEM_ID_REQUIRED"));
        }
        // 실험 엔드포인트도 게이트 우회 통로가 되지 않게, 발급 가능한
        // 주문(paid + active entitlement + ready 사본)만 허용한다
        var rows = jdbc.queryForList(
                "SELECT wc.object_key, o.status AS order_status, e.status AS ent_status "
                        + "FROM watermarked_copy wc "
                        + "JOIN order_item oi ON oi.id = wc.order_item_id "
                        + "JOIN orders o ON o.id = oi.order_id "
                        + "LEFT JOIN entitlement e ON e.order_item_id = oi.id "
                        + "WHERE wc.order_item_id = ? AND wc.status = 'ready' "
                        + "ORDER BY wc.asset_version DESC LIMIT 1",
                req.orderItemId());
        if (rows.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("code", "COPY_NOT_READY"));
        }
        var row = rows.get(0);
        if (!"paid".equals(row.get("order_status"))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("code", "ORDER_NOT_PAID"));
        }
        if (!"active".equals(row.get("ent_status"))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("code", "ENTITLEMENT_INACTIVE"));
        }
        long ttl = req.ttlSeconds() == null ? 60
                : Math.clamp(req.ttlSeconds(), MIN_TTL_SEC, MAX_TTL_SEC);
        var issued = presigns.presign((String) row.get("object_key"),
                Duration.ofSeconds(ttl));
        return ResponseEntity.ok(Map.of(
                "objectKey", issued.objectKey(),
                "url", issued.url(),
                "expiresAt", issued.expiresAt().toString()));
    }
}
