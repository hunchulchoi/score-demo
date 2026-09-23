-- M3-1: 스트리밍 실패도 오류 코드와 retryable 여부를 기록한다.
-- 'failed' 행(STREAM_INTERRUPTED)에만 값이 있고 allowed/denied는 NULL.
ALTER TABLE download_attempt ADD COLUMN retryable BOOLEAN;
