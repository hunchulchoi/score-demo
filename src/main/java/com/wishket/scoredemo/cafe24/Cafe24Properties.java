package com.wishket.scoredemo.cafe24;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 카페24 테스트몰 OAuth 설정. clientSecret은 .env/비밀 저장소에만 두고
 * 로그·응답·커밋에 노출하지 않는다.
 */
@ConfigurationProperties(prefix = "score.cafe24")
public record Cafe24Properties(
        String mallId,
        String clientId,
        String clientSecret,
        String redirectUri,
        /** 카페24 인가 요청 형식은 콤마 구분 문자열 */
        String scopes,
        /** admin API의 X-Cafe24-Api-Version 헤더 값 */
        String apiVersion,
        /** cafe24_token 저장 암호화 키 — 비어 있으면 client_secret+mall_id에서 유도 */
        String tokenKey,
        /** 웹훅 수신 URL 시크릿 — 등록 URL의 비밀성으로 출처를 검증한다.
         *  비어 있으면 시크릿 검증 없이 수신(verified=false로 기록). */
        String webhookSecret) {
}
