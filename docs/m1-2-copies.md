# M1-2 · 주문 항목·원본 버전별 사본 생성과 MinIO 저장

## 목표(Plane 이슈 기준)

- `order_item` × `asset.version`을 키로 `watermarked_copy` 생성
- private copy 버킷에 업로드 → 검증 성공 시에만 DB를 사용 가능(ready)으로 확정
- 재시도·중복 요청은 동일 사본 재사용, 명시적 재생성만 새 버전
- 객체 키는 랜덤·개인정보 없음 / 동시 요청에도 사본 하나 / 원본 교체 시 덮어쓰기 없이 버전 구분 / DB 실패 시 고아 객체 정리

## 구현

`copies/CopyService.java`

- `getOrCreate(orderItemId)`:
  1. order_item+orders 조회(없으면 `NoSuchElementException`), 최신 asset version 조회(없으면 `IllegalStateException`)
  2. `(order_item_id, asset_version)` 기존 행 확인:
     - `ready` + 객체 존재(headObject) **및 sha256 메타데이터 일치** → 그대로 반환(재사용)
     - `ready`인데 객체 없음/체크섬 불일치 → 행+객체 함께 삭제 후 재생성(미존재·오염 복구)
     - `generating` → 완료 폴링(최대 30s), 60s 이상 stale이면 행+객체 정리 후 재생성
     - `failed` 등 → 행+객체 정리 후 재생성
  3. 없으면 `create()`: `generating` 행 먼저 INSERT(UNIQUE 제약이 동시 생성을 직렬화, 패자는 DuplicateKeyException→폴링으로 전환) → 원본 getObject → `WatermarkService.apply` → `copies/{uuid}.pdf` putObject(sha256 메타데이터) → headObject로 sha256+크기 대조 → `ready` 확정
- 실패 경로: 업로드/검증/DB 확정 어디서든 실패하면 사본 객체 삭제(best-effort) + generating 행 삭제(실패 시 suppressed로 붙이고 stale 정리에 위임) → 고아 객체·고아 행 모두 남기지 않음
- `regenerate(orderItemId)`: 명시적 재생성 — 진행 중인 generating은 완료/stale까지 기다려 직렬화한 뒤 기존 행+객체 삭제 후 재생성
- `traceIdFor(orderItemId)`: `TRC-` + sha256("order-item:{id}") 상위 12hex — 결정적·불투명·PII 없음
- 워터마크 앵커는 샘플 매니페스트의 `watermarkAnchor`를 productId로 매핑(기본 center)

## 설계 결정

- **선 INSERT 후 업로드**: `(order_item_id, asset_version)` UNIQUE가 단일 생성자를 보장. 패자는 폴링으로 winner의 완료를 기다려 같은 사본을 돌려받는다
- **검증 후 ready**: putObject 직후 headObject로 sha256 메타데이터+contentLength 대조 — 검증 전 ready 노출 없음
- **고아 객체 전략**: 행을 지우는 모든 경로는 객체 키도 함께 best-effort 삭제(행만 지우면 고아). deleteObject 자체가 실패하면 warn 로그(수동/배치 정리 대상으로 한계 문서화)
- **재사용 신뢰**: ready 재사용 시에도 head로 sha256을 대조 — 스토리지 객체가 교체/손상됐으면 재생성
- **`failed` 상태**: 스키마 CHECK는 허용하지만 현재 구현은 실패 시 행을 삭제한다(재시도 친화). 감사 목적의 failed 보존은 M3에서 필요 시 도입

## 테스트/증빙

`copies/CopyServiceTest.java` — Testcontainers PG + 인메모리 S3 페이크 (총 18건):

- ready 생성·랜덤 키(PII 없음)·체크섬 일치·워터마크 텍스트에 traceId
- 재호출 재사용(행 1개·객체 1개)
- **동시 8스레드 → 사본 1개**(UNIQUE 직렬화 + 폴링 재사용)
- asset version 2 추가 → 새 사본·새 키, v1 객체/행 보존
- 업로드 실패 → 행·객체 모두 정리, **같은 orderItem** 재시도 성공
- head 검증 불일치 → 고아 객체 삭제 + 행 삭제
- ready 행의 객체 미존재 → 새 사본으로 복구(행도 새 id)
- **ready 행의 객체 체크섬 오염 → 재생성 + 오염 객체 삭제**
- **stale generating 행(120s) → 행+잔여 객체 정리 후 재생성**
- **명시적 regenerate → 새 키, 이전 객체 삭제, 행 1개 유지**
- 미지 order_item → NoSuchElement, asset 없는 상품 → IllegalState
- 주문 항목마다 다른 traceId, 샘플 7종 전부 사본의 모든 페이지에 traceId 존재

## 한계/다음 단계

- 다운로드 승인 시 사본 연결·스트리밍은 M2-4
- generating 대기 30s 초과 시 호출자에게 예외 — 운영 재시도 정책은 M3-1
- deleteObject 실패의 고아 객체는 로그+수동 정리(운영 시 버킷 라이프사이클/스위프 작업 권장)
