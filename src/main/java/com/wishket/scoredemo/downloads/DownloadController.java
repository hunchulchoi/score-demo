package com.wishket.scoredemo.downloads;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * M2-2 다운로드 게이트: 인증 주체의 소유권·결제·만료·횟수·사본 상태를 판정한다.
 * 허용 시 200 JSON(남은 횟수·만료) — 실제 파일 스트리밍은 M2-3에서 같은 경로로 확장.
 * 타인/없는 주문은 404로 통일해 존재 여부를 새지 않는다.
 */
@RestController
public class DownloadController {

    private final DownloadService downloads;

    public DownloadController(DownloadService downloads) {
        this.downloads = downloads;
    }

    @GetMapping("/api/orders/{orderId}/items/{itemId}/download")
    public ResponseEntity<Map<String, Object>> download(
            @AuthenticationPrincipal UserDetails user,
            @PathVariable long orderId, @PathVariable long itemId) {
        var d = downloads.evaluate(orderId, itemId, user.getUsername());
        return switch (d.kind()) {
            case NOT_FOUND -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("code", "NOT_FOUND"));
            case DENIED -> ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("code", d.code()));
            case ALLOWED -> {
                var body = new LinkedHashMap<String, Object>();
                body.put("code", "ALLOWED");
                body.put("orderItemId", itemId);
                body.put("remainingDownloads", d.remainingDownloads());
                // Instant.toString() = ISO-8601
                body.put("expiresAt",
                        d.expiresAt() == null ? null : d.expiresAt().toString());
                yield ResponseEntity.ok(body);
            }
        };
    }
}
