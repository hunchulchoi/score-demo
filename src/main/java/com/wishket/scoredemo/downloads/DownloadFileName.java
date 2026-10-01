package com.wishket.scoredemo.downloads;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 다운로드 파일명 규칙: {@code {제목}_{traceId}_{yyyy-MM-dd}_{HH-mm-ss}.pdf}.
 * 시각은 KST. traceId는 사본 본문 워터마크·QR과 같은 값이라 유출 파일만으로
 * 주문 항목을 역추적할 수 있다.
 *
 * <p>Content-Disposition은 RFC 5987/6266에 따라 ASCII fallback(filename)과
 * UTF-8(filename*)을 함께 싣는다 — 한글 제목은 filename*에 percent-encode된다.
 */
public final class DownloadFileName {

    /** app.js SCORE_NAMES와 같은 표시명 — 다운로드 파일명의 '제목'으로 쓰인다 */
    private static final Map<String, String> TITLES = Map.of(
            "prod-score-001", "에튀드 연습곡",
            "prod-score-002", "소나타 데모",
            "prod-score-003", "행진곡 데모",
            "prod-score-004", "왈츠 데모",
            "prod-score-005", "표지 악보 데모",
            "prod-score-006", "레터 악보 데모",
            "prod-score-007", "혼합 크기 악보");

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
    private static final int TITLE_MAX = 60;
    // 파일명 금지 문자(Windows/macOS 공통)와 제어문자
    private static final Pattern UNSAFE = Pattern.compile("[\\\\/:*?\"<>|\\p{Cntrl}]");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    // RFC 5987 attr-char
    private static final String ATTR =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
                    + "!#$&+-.^_`|~";

    private DownloadFileName() { }

    /** utf8: 실제 제목이 든 파일명, ascii: 구형 클라이언트용 ASCII fallback. */
    public record Name(String utf8, String ascii) {
        public String contentDisposition() {
            return "attachment; filename=\"" + ascii + "\""
                    + "; filename*=UTF-8''" + encode(utf8);
        }
    }

    public static Name of(String productId, String traceId, Instant when) {
        String ts = TS.format(when.atZone(KST));
        String title = sanitizeTitle(TITLES.getOrDefault(productId, productId));
        return new Name(
                title + "_" + traceId + "_" + ts + ".pdf",
                asciiOnly(productId) + "_" + traceId + "_" + ts + ".pdf");
    }

    static String sanitizeTitle(String raw) {
        String t = SPACES.matcher(UNSAFE.matcher(raw).replaceAll(""))
                .replaceAll(" ").trim();
        while (t.endsWith(".")) {
            t = t.substring(0, t.length() - 1); // Windows 끝점 금지
        }
        if (t.length() > TITLE_MAX) {
            t = t.substring(0, TITLE_MAX).trim();
        }
        return t.isEmpty() ? "score" : t;
    }

    private static String asciiOnly(String s) {
        String t = s.replaceAll("[^A-Za-z0-9._-]", "-");
        return t.isEmpty() ? "score" : t;
    }

    private static String encode(String s) {
        var sb = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (ATTR.indexOf(c) >= 0) {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format("%02X", c));
            }
        }
        return sb.toString();
    }
}
