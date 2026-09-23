package com.wishket.scoredemo.downloads;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 다운로드 판정 정책 — 만료 경계와 재다운로드 규칙을 설정으로 명시한다.
 *
 * <ul>
 *   <li>{@code score.download.expiry-inclusive}: false(기본)이면
 *       {@code expires_at} 시각부터 거부(exclusive 경계). true이면 그 시각까지 허용.</li>
 *   <li>재다운로드 규칙: 성공적 전송 1회가 {@code download_count} 1회를 소비한다
 *       (차감 시점은 M2-3 스트리밍). 거부된 요청은 카운트를 소비하지 않고
 *       감사 로그만 남는다.</li>
 * </ul>
 */
@ConfigurationProperties(prefix = "score.download")
public class DownloadProperties {

    /** true이면 expires_at 시각까지 허용(inclusive), false이면 그 시각부터 거부 */
    private boolean expiryInclusive = false;

    public boolean isExpiryInclusive() {
        return expiryInclusive;
    }

    public void setExpiryInclusive(boolean expiryInclusive) {
        this.expiryInclusive = expiryInclusive;
    }
}
