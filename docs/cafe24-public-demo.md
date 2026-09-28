# Cafe24 관리자 데모 현황 공개 조회

## 변경 사항

- `/cafe24.html`을 공개 정적 페이지로 추가하고 홈 로그인 영역에서 연결했다.
- 운영자 로그인 후 `주문 운영` 화면의 `운영자 메뉴`에도
  `Cafe24 연동 현황` 링크를 추가했다. 메뉴는 운영자 화면이 열릴 때 표시된다.
- `GET /api/demo/cafe24`를 비로그인 조회로 허용했다. 캐시는 `no-store`다.
- 화면은 연결 상태와 합성 악보 상품 최대 3개의 동기화 상태를 표시한다.
- 기존 `/api/admin/cafe24/**` 연결·상품 등록·정리 API는 OPERATOR 인증을 유지한다.

## 공개 API 계약

```json
{
  "connected": false,
  "products": [
    {
      "productId": "prod-score-001",
      "name": "[DEMO] 합성 악보 prod-score-001",
      "assetVersion": 1,
      "syncStatus": "not_synced"
    }
  ]
}
```

`connected`는 저장된 OAuth 연결 정보의 유무다. Cafe24 서버에 실시간 접속해
검증한 결과는 아니다. `syncStatus`는 로컬 상품 매핑 상태이며 매핑 전에는
`not_synced`다. 페이지는 이 응답을 읽어 표시만 한다.

공개 상품 후보는 내장 합성 샘플 매니페스트의 상품 ID로 제한한다. 일반 상품이
`asset`에 추가되어도 응답에 포함되지 않으며, 허용 목록 적용 후 최대 3건을
고른다. 매핑 상태는 상품 ID와 원본 버전이 모두 일치할 때만 표시한다.

공개 응답에는 몰 ID, 토큰, 외부키, Cafe24 상품 번호, 오류 원문을 포함하지 않는다.
주문·결제·환불의 실제 Cafe24 연동도 이 화면에 표시하지 않는다. 실제 Cafe24
관리자 사이트를 여는 기능이 아니라 이 프로젝트의 관리자 데모 현황이다.

## 검증

- `AuthzIntegrationTest.cafe24DemoOverviewIsPublicAndOmitsAdminIdentifiers`:
  비로그인 조회 성공, 공개 필드 제한, 정적 페이지 접근, 기존 관리자 API의 401.
- `AuthzIntegrationTest.cafe24DemoOverviewExcludesOtherAssetsAndStaleMappings`:
  일반 상품 혼입과 기존 버전 매핑을 공개 목록/상태에서 제외.
- `tests/ui.test.cjs`: 홈 링크, 페이지 랜드마크와 라이브 영역,
  공개 API만 호출하는 클라이언트 스크립트, 운영자 메뉴 연결.
