-- M4-1: 카페24 OAuth 토큰 저장 + 인가 state(CSRF 방지, 단회용)
CREATE TABLE cafe24_token (
    mall_id                   VARCHAR(64) PRIMARY KEY,
    access_token              TEXT NOT NULL,
    refresh_token             TEXT NOT NULL,
    scope                     TEXT,
    expires_at                TIMESTAMPTZ,
    refresh_token_expires_at  TIMESTAMPTZ,
    issued_at                 TIMESTAMPTZ,
    updated_at                TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE oauth_state (
    state       VARCHAR(128) PRIMARY KEY,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
