# M4-1 — 카페24 테스트몰 OAuth 연결

## 구현

| 구성요소 | 파일 | 역할 |
|---|---|---|
| 설정 | `Cafe24Properties` (`score.cafe24.*` ← `CAFE24_*` env) | mall_id·client_id·secret·redirect_uri·scopes·api-version·token-key |
| 서비스 | `Cafe24OAuthService` | 인가 URL·state, 코드→토큰 교환, 갱신·회전, 401→재시도, 재인증 신호 |
| 암호화 | `Cafe24TokenCipher` | 저장 토큰 AES-256-GCM(`v1:` 접두사), 키=CAFE24_TOKEN_KEY 또는 client_secret+mall_id 유도 |
| 컨트롤러 | `Cafe24OAuthController` | install(302)·callback·status·refresh·verify + 예외→`{"code"}` 매핑 |
| 스키마 | `V6__cafe24_oauth.sql` | `cafe24_token`(몰당 1행 UPSERT), `oauth_state`(단회용·TTL 10분) |
| 보안 | `SecurityConfig` | `/oauth/cafe24/callback`만 permitAll — state가 CSRF 역할. `/api/admin/cafe24/**`는 OPERATOR |

## 흐름

1. 운영자가 `GET /api/admin/cafe24/install` → 302로 카페24 인가 URL
   (`https://{mall}.cafe24api.com/api/v2/oauth/authorize`, scope 콤마 구분)
2. 브라우저에서 테스트몰 계정으로 동의 →
   `GET /oauth/cafe24/callback?code&state` (공개 경로, 단회용 state 검증)
3. `POST /api/v2/oauth/token`에 `Basic base64(client_id:secret)` +
   `grant_type=authorization_code` → 토큰을 `cafe24_token`에 저장
   (access 2h, refresh 14d — 카페24는 갱신마다 refresh도 회전, 이전 것 폐기)
4. `GET /api/admin/cafe24/verify` → `GET /api/v2/admin/products?limit=1`에 Bearer 호출(실측: `admin/mall`은 없는 경로라 404).
   401이면 갱신 후 1회 재시도, 실패 시 `needs_reauth`
5. `accessToken()`은 만료 60초 전부터 선제 갱신(만료 파싱 불가 시에도 갱신 — fail closed)

## 안전 장치 (리뷰 반영)

- **설정 가드**: `redirect_uri`는 `https://`만 허용, `mall_id`는
  `^[a-z0-9][a-z0-9-]*$`(호스트 인젝션 방지) — 위반 시 설정 오류로 거부.
- **state 수명주기**: 교환 성공 후에만 소비 — 업스트림 실패 시 state가 남아
  새 코드로 재시도 가능. TTL 10분, 만료/재사용은 BAD_STATE.
- **갱신 경합**: 회전형 refresh token의 동시 갱신은 직렬화 + 5초 dedup +
  실패 후 재확인으로 방어 — 다른 스레드가 이미 회전했으면 성공 간주.
- **저장 암호화**: access/refresh token은 AES-256-GCM 암호문으로 저장.
  `CAFE24_TOKEN_KEY` 미설정 시 client_secret+mall_id에서 키 유도.
- **노출 차단**: 예외는 `{"code"}`만 반환(업스트림 본문·내부 메시지 미포함),
  응답·로그에 토큰/시크릿 원문 없음.
- **타임스탬프**: 카페24는 오프셋 있는/없는 ISO 시각을 혼용 — 오프셋 없는
  형식은 KST(+09:00)로 해석.

## 미지원/제약 (사실 기록)

- **PKCE**: 카페24 공식 문서에 PKCE 파라미터 명시 없음 — state만 사용.
  코드 탈취 시 선착순 교환 가능성은 HTTPS + 짧은 state TTL로 완화.
- 인가 코드는 1분 내 단회용 — 콜백이 늦으면 TOKEN_EXCHANGE_FAILED로 실패.
- 발주사 운영몰 사용 금지 — `nettlica` 테스트몰만 대상(절차적 제약,
  코드는 mall_id 문자셋만 강제).
- 토큰은 DB(`cafe24_token`)에 암호문으로 저장. `status()`는
  connected/mallId/scope/만료시각만 반환.

## 재현 절차 (사람 동의 필요)

전제: `.env`에 `CAFE24_*` 설정 + `CAFE24_REDIRECT_URI`가 가리키는 공개
HTTPS 도메인이 이 api(8080)로 프록시되어 있을 것.
포트 바인딩: `API_BIND=0.0.0.0 docker compose up -d api` (기본은 127.0.0.1).

```bash
# 1. 운영자 로그인(브라우저 또는 curl 쿠키)
# 2. https://<도메인>/api/admin/cafe24/install 을 브라우저로 열기
#    → 카페24 동의 화면 → 동의 → 콜백 "연동 완료"
# 3. 확인
curl -b op.cookie https://<도메인>/api/admin/cafe24/status   # connected:true
curl -b op.cookie https://<도메인>/api/admin/cafe24/verify   # status:ok, upstreamStatus:200
curl -b op.cookie -X POST https://<도메인>/api/admin/cafe24/refresh  # status:refreshed
```

## 테스트

- `Cafe24OAuthServiceTest`(17건, Testcontainers PG + MockRestServiceServer):
  인가 URL 파라미터·state 저장/단회용·TTL 만료·Basic 헤더와 폼 파라미터·
  토큰 저장(암호문)·마스킹·갱신 회전·갱신 실패→REAUTH_REQUIRED·
  동시 갱신 단일화·교환 실패 시 state 보존·미연결→not_connected·
  401→갱신→재시도 성공·갱신 실패→needs_reauth·HTTPS/mall_id 가드·
  오프셋 없는 시각 KST 해석·refresh_token 누락 거부
- `AuthzIntegrationTest.cafe24EndpointsAuthorization`: 콜백 공개+state 400,
  admin 경로 미인증 401/구매자 403/운영자 200
