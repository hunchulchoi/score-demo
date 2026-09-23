package com.wishket.scoredemo.downloads;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 다운로드 판정 정책 — 만료 경계와 재다운로드 규칙을 설정으로 명시한다.
 *
 * <ul>
 *   <li>{@code score.download.expiry-inclusive}: false(기본)이면
 *       {@code expires_at} 시각부터 거부(exclusive 경계). true이면 그 시각까지 허용.</li>
 *   <li>재다운로드 규칙: 응답 시작(사본 스트림 오픈 + 조건부 차감 성공) 1회가
 *       {@code download_count} 1회를 소비한다. 전송 도중 클라이언트가 중단해도
 *       카운트는 복구되지 않으며 재시도는 새 다운로드로 차감된다.
 *       거부된 요청은 카운트를 소비하지 않고 감사 로그만 남는다.</li>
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
