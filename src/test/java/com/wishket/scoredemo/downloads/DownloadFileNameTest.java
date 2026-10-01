package com.wishket.scoredemo.downloads;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import org.junit.jupiter.api.Test;

/**
 * 다운로드 파일명 규칙: {제목}_{traceId}_{날짜}_{시각}.pdf — 시각은 KST.
 * Content-Disposition은 ASCII fallback(filename) + UTF-8(filename*) 둘 다 실어
 * 오래된 클라이언트와 한글 제목을 모두 지원한다.
 */
class DownloadFileNameTest {

    private static final Instant FIXED = Instant.parse("2026-09-23T12:00:00Z");
    // → KST 2026-09-23 21:00:00

    @Test
    void buildsTitleIdDateTimePattern() {
        var n = DownloadFileName.of("prod-score-001", "TRC-9F3K-22QX", FIXED);

        assertThat(n.utf8())
                .isEqualTo("에튀드 연습곡_TRC-9F3K-22QX_2026-09-23_21-00-00.pdf");
        assertThat(n.ascii())
                .isEqualTo("prod-score-001_TRC-9F3K-22QX_2026-09-23_21-00-00.pdf");
    }

    @Test
    void headerCarriesAsciiFallbackAndEncodedUtf8() {
        var n = DownloadFileName.of("prod-score-001", "TRC-9F3K-22QX", FIXED);
        String cd = n.contentDisposition();

        assertThat(cd).startsWith("attachment; filename=\"" + n.ascii() + "\"")
                .contains("filename*=UTF-8''");
        String enc = cd.substring(cd.indexOf("filename*=UTF-8''")
                + "filename*=UTF-8''".length());
        assertThat(URLDecoder.decode(enc, StandardCharsets.UTF_8))
                .as("filename* 디코드 왕복").isEqualTo(n.utf8());
    }

    @Test
    void unknownProductFallsBackToProductIdTitle() {
        var n = DownloadFileName.of("prod-x", "TRC-AAAA-0001", FIXED);
        assertThat(n.utf8()).startsWith("prod-x_TRC-AAAA-0001_");
    }

    @Test
    void unsafeCharsRemovedAndEmptyTitleBecomesScore() {
        var n = DownloadFileName.of("we/ird\\prod*?\"<>|uct", "TRC-AAAA-0001", FIXED);
        assertThat(n.utf8())
                .doesNotContain("/", "\\", "*", "?", "\"", "<", ">", "|");
        var blank = DownloadFileName.of("prod-score-001", "TRC-AAAA-0001", FIXED);
        assertThat(DownloadFileName.sanitizeTitle("   ")).isEqualTo("score");
        assertThat(blank.utf8()).startsWith("에튀드 연습곡_");
    }

    @Test
    void titleIsTruncatedToKeepNameReasonable() {
        var longTitle = "비".repeat(80);
        assertThat(DownloadFileName.sanitizeTitle(longTitle).length())
                .isLessThanOrEqualTo(60);
    }
}
