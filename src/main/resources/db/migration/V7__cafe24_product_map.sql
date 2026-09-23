-- M4-2: 자체 외부키·원본 버전 ↔ 카페24 상품번호 매핑
-- external_key는 카페24 custom_product_code에 실어 보내는 자체 상품코드다.
-- product_id+asset_version 복합 FK로 매핑이 실제 원본 버전을 가리키게 강제한다.

CREATE TABLE cafe24_product_map (
    external_key   TEXT PRIMARY KEY
                   CHECK (length(external_key) BETWEEN 1 AND 40),
    product_id     TEXT        NOT NULL,
    asset_version  INT         NOT NULL,
    product_no     BIGINT,
    status         TEXT        NOT NULL
                   CHECK (status IN ('registered', 'updated', 'unchanged',
                                     'deleted', 'failed')),
    last_error     TEXT,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (product_id, asset_version) REFERENCES asset (product_id, version)
);

CREATE INDEX idx_cafe24_product_map_product ON cafe24_product_map (product_id);
