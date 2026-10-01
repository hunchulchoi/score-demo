package com.wishket.scoredemo.downloads;

import java.io.IOException;

import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * 다운로드 엔드포인트: 매 요청 권한 판정(M2-2) 후 private MinIO 사본을
 * 서버 경유로 스트리밍한다(M2-3). 직접 객체 URL은 절대 노출하지 않는다.
 *
 * <p>Range 요청은 지원하지 않는다(헤더 무시, 항상 전체 본문 200).
 * 카운트는 응답 시작 시점에 차감되므로 클라이언트 중단은 소비된 카운트를
 * 되돌리지 않는다 — 재시도는 새 다운로드로 카운트된다.
 */
@RestController
public class DownloadController {

    private static final Logger log = LoggerFactory.getLogger(DownloadController.class);

    private final DownloadService downloads;

    public DownloadController(DownloadService downloads) {
        this.downloads = downloads;
    }

    @GetMapping("/api/orders/{orderId}/items/{itemId}/download")
    public void download(@AuthenticationPrincipal UserDetails user,
                         @PathVariable long orderId, @PathVariable long itemId,
                         HttpServletResponse res) throws IOException {
        var r = downloads.open(orderId, itemId, user.getUsername());
        switch (r.decision().kind()) {
            case NOT_FOUND -> writeCode(res, 404, "NOT_FOUND");
            case DENIED -> writeCode(res, 403, r.decision().code());
            case ALLOWED -> {
                // 파일명: {제목}_{traceId}_{날짜}_{시각} — traceId는 사본
                // 워터마크·QR과 동일해 유출 파일의 주문 항목 역추적이 된다
                res.setContentType(MediaType.APPLICATION_PDF_VALUE);
                res.setHeader(HttpHeaders.CACHE_CONTROL, "no-store, private");
                res.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                        r.fileName().contentDisposition());
                res.setHeader("X-Content-Type-Options", "nosniff");
                if (r.contentLength() != null) {
                    res.setContentLengthLong(r.contentLength());
                }
                try (var in = r.stream()) {
                    in.transferTo(res.getOutputStream());
                } catch (IOException e) {
                    // 클라이언트 중단 — 카운트는 응답 시작에 이미 차감됨.
                    // M3-1: 스트리밍 실패를 감사에 기록한다
                    downloads.recordStreamFailure(r.decision().entitlementId());
                    log.debug("다운로드 스트림 중단 item={}: {}", itemId,
                            e.getMessage());
                }
            }
        }
    }

    private void writeCode(HttpServletResponse res, int status, String code)
            throws IOException {
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        res.getWriter().write("{\"code\":\"" + code + "\"}");
    }
}
