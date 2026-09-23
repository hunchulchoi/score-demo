-- M3-1: 스트리밍 중단도 download_attempt에 기록한다.
-- 카운트는 응답 시작 시점에 이미 차감되므로 'allowed' 행은 남고,
-- 전송 중단은 별도 'failed' 행(reason=STREAM_INTERRUPTED)으로 남긴다.
ALTER TABLE download_attempt DROP CONSTRAINT download_attempt_decision_check;
ALTER TABLE download_attempt ADD CONSTRAINT download_attempt_decision_check
    CHECK (decision IN ('allowed', 'denied', 'failed'));
