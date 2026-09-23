# M0-4 — 데모 구매자 인증·권한 경계와 시드

이슈: SCOREPDF-4 `[M0-4] 데모 구매자 인증·권한 경계와 시드`

## 산출물

- `config/SecurityConfig` — 세션 기반 인증, 역할 분리, 401/403 핸들링
- `auth/AuthController` — `POST /api/auth/login`, `POST /api/auth/logout`, `GET /api/me`
- `orders/OrdersController` — `GET /api/orders`, `GET /api/orders/{id}` (본인 주문만)
- `orders/AdminOrdersController` — `GET /api/admin/orders` (운영자)
- `seed/DemoDataSeeder` — buyer-a→prod-score-001, buyer-b→prod-score-002 'paid' 주문+entitlement 시드(멱등)

## 인증·인가 설계

- **세션 로그인**: 인증 성공 시 `JSESSIONID` 쿠키(HttpOnly, SameSite=Strict). URL·로그에 토큰·개인정보 없음
- **역할**: `buyer-a`/`buyer-b`=BUYER, `operator`=OPERATOR — 인메모리 UserDetailsService + BCrypt
- **인가 경계**: `/api/admin/**`는 OPERATOR만, `/api/**`는 BUYER만. 운영자가 buyer 목록을 열어도 403(역할 분리)
- **주체 확정**: principal의 username만 신뢰. client가 보낸 buyerId를 받는 경로 없음
- **IDOR**: `GET /api/orders/{id}`는 `buyer_id = principal` 조건으로 조회 → 타인 주문은 존재 여부를 새지 않게 404
- **CSRF**: 비활성화하되 `Sec-Fetch-Site: cross-site` 상태변경 요청을 403으로 차단(REQUEST 디스패치만). SameSite=Strict와 병행 — 공유 사이트 도메인 배포 시 정식 CSRF 토큰으로 교체 필요(M4 노트)
- **세션 고정 방어**: 로그인 성공 시 기존 세션이 있으면 `changeSessionId()`로 ID 회전
- **쿠키 Secure**: `COOKIE_SECURE=true`로 HTTPS 배포 시 활성화(로컬 HTTP 기본값 false)

## 테스트/증빙 (2026-09-23)

- `AuthzIntegrationTest` (Testcontainers + 실서버, 10건): 미인증 401, 잘못된 비밀번호·미지 유저·깨진 본문 401/400, cross-site POST 403, buyer 본인 주문만, 양방향 IDOR 404(타인/미존재 주문 구분 불가), buyer→admin 403, operator→admin 200(양쪽 주문 본문 단언)·buyer 경로 403·me/logout 개방, 로그아웃 세션 무효 401, 쿠키 속성 단언
- 실환경 검증(컨테이너+원격 dev 인프라): 미인증 401, buyer-a 로그인 후 자기 주문만, buyer-b 주문 접근 404, admin 403, operator admin 200. 데모 주문 시드 로그 확인

## 한계

- 계정은 인메모리 데모 — 실 사용자 저장소·회원가입 없음(공고 범위 외)
- 데모 비밀번호는 합성 기본값, env 재정의 가능 — 운영 비밀 아님
- 세션은 단일 인스턴스 메모리 — 수평 확장 시 세션 저장소 필요(M3 운영 노트)
