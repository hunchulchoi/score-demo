-- M4-3 리뷰 반영: 웹훅 출처 검증 결과 플래그.
-- URL path 시크릿이 일치해 수신된 이벤트만 verified=true.
-- 카페24 웹훅은 HMAC 서명을 제공하지 않으므로 등록 URL의 비밀성이
-- 출처 증명 수단이다.
ALTER TABLE cafe24_webhook_event
    ADD COLUMN verified BOOLEAN NOT NULL DEFAULT false;
