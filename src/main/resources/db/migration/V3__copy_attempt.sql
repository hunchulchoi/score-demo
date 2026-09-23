-- M3-1: 사본 생성 파이프라인의 단계별 실패 기록.
-- 실패 시 watermarked_copy 행은 정리되므로 오류 코드/retryable은 별도 감사로 남긴다.
CREATE TABLE copy_attempt (
    id            BIGSERIAL PRIMARY KEY,
    order_item_id BIGINT NOT NULL REFERENCES order_item (id) ON DELETE CASCADE,
    stage         TEXT        NOT NULL CHECK (stage IN ('fetch', 'render', 'upload', 'commit', 'wait')),
    code          TEXT        NOT NULL,
    retryable     BOOLEAN     NOT NULL,
    detail        TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_copy_attempt_item ON copy_attempt (order_item_id, id);
