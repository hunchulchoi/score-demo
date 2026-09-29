# M4-4 — 카페24 테스트몰 통합 인수·운영 절차

MVP는 **로컬/별도 서버의 Spring Boot·Postgres·MinIO**와 **카페24 무료
테스트몰**의 조합이다. 쇼핑몰 내부에 백엔드를 배포하지 않는다. 이 문서는
연결 데모 재현, 공개 URL 수명, 토큰·상품 운영, 로그 마스킹, 발주사
환경 전환 체크리스트를 묶은 인수 문서다.

## 1. 인프라 경계

```
브라우저 ──HTTPS──▶ score-demo.devfor.link ──프록시──▶ 이 머신 :8080 (api 컨테이너)
                                                        │  ├─ Postgres(원격 dev.devfor.link 또는 로컬)
                                                        │  └─ MinIO(원격 dev.devfor.link 또는 로컬)
api ──HTTPS──▶ nettlica.cafe24api.com (Admin API·OAuth)
api ◀──HTTPS── nettlica (실시간 웹훅 POST /api/cafe24/webhook/{secret})
```

- `compose.yaml`은 `.env`의 원격 DB/MinIO를 참조, `compose.local.yaml`은
  완전 로컬 스택. 어느 쪽이든 카페24 호출은 컨테이너에서 나간다.
- 카페24 테스트몰(`nettlica`)은 외부 SaaS — 발주사 운영몰과 무관하며
  합성 상품(`[DEMO]` 접두)/테스트 주문만 둔다.

## 2. 공개 HTTPS 주소 수명

| 용도 | 경로 | 비고 |
|---|---|---|
| OAuth 콜백 | `https://score-demo.devfor.link/oauth/cafe24/callback` | 앱에 등록된 redirect_uri와 정확히 일치해야 함 |
| 웹훅 수신 | `https://score-demo.devfor.link/api/cafe24/webhook/{CAFE24_WEBHOOK_SECRET}` | 시크릿은 URL에 포함, 문서·스크린샷에 기록 금지 |
| 시연 UI | `https://score-demo.devfor.link/` (+`/cafe24.html` 공개 조회) | |

- **실행**: 프록시가 이 머신 `:8080`으로 라우팅되게 유지(`API_BIND=0.0.0.0`
  로 api 기동). tailscale 경유 시 `100.104.176.8:8080`이 타깃.
- **종료**: api 컨테이너를 내리면 콜백/웹훅 모두 차단. 카페24는 2xx 아닌
  웹훅 응답을 재시도하므로 장기 중단 시 개발자센터에서 등록 URL을 제거한다.
- HTTPS가 꺼지면 OAuth `install`이 `HTTPS_REQUIRED`를 거부 — 콜백은
  반드시 HTTPS.

## 3. 토큰 수명·교체

- access token 2시간 / refresh token 14일(갱신 시 회전·연장) —
  `Cafe24OAuthService.refresh()`가 만료 60초 전 자동 갱신, 동시 갱신
  경합은 직렬화.
- 저장: `cafe24_token`에 AES-256-GCM(`v1:` 접두) — 키는
  `CAFE24_TOKEN_KEY`, 없으면 `client_secret+mall_id`에서 유도.
- **교체 필요 상황**: `GET /api/admin/cafe24/verify`(실제 upstream 호출)가
  `needs_reauth`를 반환하면 → `GET /api/admin/cafe24/install`로 브라우저
  재동의(권한 변경 시에도 필요). `status`는 저장된 토큰 메타데이터만
  보여주므로 upstream 유효성은 verify로 확인한다.
- 토큰 무효화: 테스트몰 관리자에서 앱 삭제 → 다음 호출이 `invalid_token`
  → 갱신 실패 → `needs_reauth`.

## 4. 테스트 상품 정리

- `POST /api/admin/cafe24/products/cleanup` — 매핑 전부 DELETE 시도.
  카페24 DELETE는 **소프트삭제**(목록·검색 소거, product_no 직접 GET은
  잔존). 실패 시 `display=F,selling=F` 비노출 폴백(`hidden` 상태로 기록).
- `deleted`/`hidden` 매핑은 tombstone — 다음 sync에서 스킵(부활 방지).
  재등록하려면 매핑 행 삭제 후 sync.
- 몰 관리자 화면에서 수동 삭제해도 됨 — 매핑은 다음 sync에서 404 감지 후
  재검색→재생성된다.

## 5. API 버전·제한 (실측)

- `X-Cafe24-Api-Version`은 **개발자 앱의 "앱 버전"과 일치**해야 함 —
  이 앱은 `2026-09-01`(`CAFE24_API_VERSION`). 틀리면 `400`.
- 주문 조회는 `start_date+end_date` 또는 `order_id` 필수 — 없으면 422.
- 웹훅 구독 API 없음(404) — 개발자센터 UI에서만 등록. 현재 테스트 앱
  화면에서 **주문 실시간 이벤트 미제공**(앱 이벤트 6종만) — 플랫폼 전체
  제한으로는 단정하지 않음.
- 상품 API 레이트리밋: 문서상 40calls/sec — 우리는 Retry-After 존중 +
  상한 10초 백오프.

## 6. 오류 로그 마스킹

- 앱 로그에 토큰·시크릿·객체 키를 출력하지 않는다(로그 누출 회귀 테스트
  `DownloadServiceTest`의 ListAppender 검증 포함).
- upstream 오류는 `{"error":{"code":N}}`의 코드만 `UPSTREAM_{status}_{code}`
  형태로 기록 — message/more_info(사람·주문 정보 포함 가능)는 싣지 않음.
- 웹훅 저장 본문은 PII 키 `[REDACTED]` 스트리핑 후 저장.

## 7. 연결 데모 (재현)

```bash
docker compose -f compose.yaml up -d --build api   # .env CAFE24_* 필요
# OAuth 동의가 안 됐으면: https://score-demo.devfor.link/ 로그인 →
#   /api/admin/cafe24/install → 동의 → 콜백
./scripts/m4-4-cafe24-e2e.sh
```

8단계(transcript `docs/evidence/m4-4/transcript.txt`):
`health → operator 로그인 → connected 확인 → 상품 sync(멱등) →
upstream 주문 조회(참조) → 웹훅 이력 → 모의 payment.approved →
구매자 다운로드 + TRC 워터마크 추출`

**모의 단계**: 6단계 권한 부여는 `/api/admin/events` 모의 이벤트다 —
테스트몰의 결제 이벤트가 로컬로 오지 않으므로 실제 결제→권한 연결은
증명하지 않는다. 카페24 주문과 로컬 주문은 별개 체계다.

## 8. 미검증 범위 (명시)

- 실 PG 승인·정산·환불 송금 — 테스트몰 무통장입금만 검증됨
- 주문 실시간 웹훅 수신 — 현재 테스트 앱 UI에서 등록 불가(수신
  엔드포인트·계약·방어는 구현돼 대기 중)
- 환불완료↔취소처리중 API 구분 — `paid`/`canceled`만으로 불가
- 대량 카탈로그·429 실측 — mock 테스트만
- 프로덕션 카페24(발주사 운영몰)·출판사 실연동 — 완전 제외

## 9. 발주사 환경 전환 체크리스트

- [ ] 운영몰 개발자 앱 별도 발급 — `CAFE24_MALL_ID/CLIENT_ID/
      CLIENT_SECRET/REDIRECT_URI` 전부 운영몰 값으로 교체, 앱 버전에
      맞춰 `CAFE24_API_VERSION` 갱신
- [ ] 운영몰 스코프 재승인 — 상품 write + 주문 read(+실시간 권한 협의)
- [ ] 결제 이벤트 경로 확정 — 웹훅 가능하면 시크릿 URL 등록, 아니면
      주문 조회 폴링 스케줄러 + 상태 전이 매핑
- [ ] 환불완료 구분 정책 — 조회 API만으로 안 되므로 추가 API(환불 상세)
      또는 관리자 확인 절차 필요
- [ ] MinIO/DB를 공유 dev 인프라에서 발주사 인프라로 교체
- [ ] 데모 계정·모의 이벤트 엔드포인트 비활성화 방안
- [ ] 개인정보 처리 — 주문 응답 화이트리스트와 웹훅 PII 스트리핑을
      운영 데이터에 맞게 재점검
