-- M0-3: 주문·권한·파일 메타데이터 스키마
-- 객체 키/레코드에 개인정보(이름·이메일)를 넣지 않는다. buyer_id는 데모 계정 ID.

CREATE TABLE orders (
    id         BIGSERIAL PRIMARY KEY,
    -- 데모 계정 ID만 허용(소문자/숫자/하이픈) — 이메일·실명 형태 차단
    buyer_id   TEXT        NOT NULL
               CHECK (buyer_id ~ '^[a-z][a-z0-9-]{1,63}$'),
    status     TEXT        NOT NULL
               CHECK (status IN ('pending', 'paid', 'refunded', 'cancelled')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE order_item (
    id         BIGSERIAL PRIMARY KEY,
    order_id   BIGINT      NOT NULL REFERENCES orders (id),
    product_id TEXT        NOT NULL,
    UNIQUE (order_id, product_id),
    -- watermarked_copy의 복합 FK 대상: 상품 일치를 DB에서 강제하기 위함
    UNIQUE (id, product_id)
);

CREATE TABLE asset (
    id           BIGSERIAL PRIMARY KEY,
    product_id   TEXT        NOT NULL,
    original_key TEXT        NOT NULL,
    version      INT         NOT NULL,
    checksum     TEXT        NOT NULL,  -- sha256 hex
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (product_id, version)
);

CREATE TABLE entitlement (
    id             BIGSERIAL PRIMARY KEY,
    order_item_id  BIGINT      NOT NULL UNIQUE REFERENCES order_item (id),
    status         TEXT        NOT NULL
                   CHECK (status IN ('active', 'expired', 'revoked', 'exhausted')),
    expires_at     TIMESTAMPTZ,
    max_downloads  INT         NOT NULL CHECK (max_downloads >= 0),
    download_count INT         NOT NULL DEFAULT 0
                   CHECK (download_count >= 0 AND download_count <= max_downloads),
    revoked_at     TIMESTAMPTZ
);

CREATE TABLE watermarked_copy (
    id            BIGSERIAL PRIMARY KEY,
    order_item_id BIGINT      NOT NULL,
    product_id    TEXT        NOT NULL,
    asset_version INT         NOT NULL,
    object_key    TEXT        NOT NULL UNIQUE,
    checksum      TEXT        NOT NULL,
    status        TEXT        NOT NULL DEFAULT 'ready'
                  CHECK (status IN ('generating', 'ready', 'failed')),
    generated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- 사본이 주문 항목의 상품과 같은 product_id인지, 해당 버전의 asset이
    -- 실제 존재하는지를 복합 FK로 강제한다
    FOREIGN KEY (order_item_id, product_id) REFERENCES order_item (id, product_id),
    FOREIGN KEY (product_id, asset_version) REFERENCES asset (product_id, version),
    UNIQUE (order_item_id, asset_version)
);

CREATE TABLE download_attempt (
    id             BIGSERIAL PRIMARY KEY,
    entitlement_id BIGINT      NOT NULL REFERENCES entitlement (id),
    decision       TEXT        NOT NULL CHECK (decision IN ('allowed', 'denied')),
    reason         TEXT,
    attempted_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_download_attempt_entitlement ON download_attempt (entitlement_id);

CREATE TABLE processed_event (
    event_id     TEXT        PRIMARY KEY,
    event_type   TEXT        NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
