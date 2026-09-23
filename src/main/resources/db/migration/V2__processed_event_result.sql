-- M2-1: 처리 이벤트 감사 확장 — 적용/거부 결과와 대상 주문을 기록한다
ALTER TABLE processed_event
    ADD COLUMN order_id     BIGINT,
    ADD COLUMN order_status TEXT,
    ADD COLUMN result       TEXT NOT NULL DEFAULT 'applied'
                            CHECK (result IN ('applied', 'rejected')),
    ADD COLUMN detail       TEXT;
