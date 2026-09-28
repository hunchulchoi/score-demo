-- M4-3: 카페24 실시간 웹훅 수신 기록.
-- 카페24 웹훅 페이로드는 고유 eventId를 싣지 않으므로 내용 해시로 중복을 제거하고,
-- 수신은 기록·매핑 계약만 담당한다(로컬 주문과 연결하지 않음 — 계약 검증용).
CREATE TABLE cafe24_webhook_event (
    id BIGSERIAL PRIMARY KEY,
    event_no INT NOT NULL,
    mall_id VARCHAR(64) NOT NULL,
    order_id VARCHAR(64),
    event_code VARCHAR(64),
    mapped_event VARCHAR(48),          -- M2 모의 이벤트에 대응시킨 계약 라벨
    dedup_key VARCHAR(64) NOT NULL,
    payload TEXT NOT NULL,             -- 원본 본문 (증빙·재처리용)
    remote_ip VARCHAR(45),
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    duplicate_of BIGINT REFERENCES cafe24_webhook_event (id)
);
-- 최초 수신건만 dedup_key 유니크 — 중복 수신은 duplicate_of로 원본을 가리킨다
CREATE UNIQUE INDEX cafe24_webhook_event_dedup
    ON cafe24_webhook_event (dedup_key) WHERE duplicate_of IS NULL;
