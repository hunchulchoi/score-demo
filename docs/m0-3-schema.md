# M0-3 — 주문·권한·파일 메타데이터 스키마

이슈: SCOREPDF-3 `[M0-3] 주문·권한·파일 메타데이터 스키마와 마이그레이션`

## 산출물

- `src/main/resources/db/migration/V1__init.sql` — Flyway V1, 전체 테이블·제약·인덱스
- `config/DatabaseUrlEnvironmentPostProcessor` — `DATABASE_URL`(postgres://…) → `spring.datasource.*` 변환. 명시된 `spring.datasource.url`이 있으면 미적용
- `META-INF/spring.factories` — Boot 4 등록 방식(`org.springframework.boot.EnvironmentPostProcessor` 키)
- `SchemaMigrationTest` — Testcontainers postgres:17로 제약·FK·재적용 검증

## 테이블

| 테이블 | 역할 | 핵심 제약 |
|---|---|---|
| `orders` | 주문 | status ∈ pending/paid/refunded/cancelled, buyer_id 형식 CHECK(합성 ID만) |
| `order_item` | 주문 항목 | FK→orders, UNIQUE(order_id, product_id), UNIQUE(id, product_id) |
| `asset` | 원본 파일 버전 | UNIQUE(product_id, version), checksum=sha256 |
| `entitlement` | 다운로드 권한 | order_item_id UNIQUE FK, status ∈ active/expired/revoked/exhausted, 0 ≤ download_count ≤ max_downloads |
| `watermarked_copy` | 생성 사본 | 복합 FK→order_item(id, product_id)·asset(product_id, version), UNIQUE(order_item_id, asset_version), object_key UNIQUE, status ∈ generating/ready/failed |
| `download_attempt` | 감사 로그 | FK→entitlement, decision ∈ allowed/denied, idx(entitlement_id) |
| `processed_event` | 이벤트 중복 방지 | event_id PK |

- 객체 키·레코드에 개인정보(이름/이메일) 없음 — `buyer_id`는 `^[a-z][a-z0-9-]{1,63}$` 형식의 데모 계정 ID만 허용.
- `watermarked_copy`의 복합 FK 2개가 ①사본의 상품이 주문 항목 상품과 일치, ②참조 asset 버전이 실존함을 DB 차원에서 강제.
- `entitlement.download_count`의 CHECK로 음수·초과 카운트를 DB 차원에서 차단(동시성은 M2에서 조건부 갱신과 함께).

## 상태 전이

```
orders.status:        pending → paid → (refunded | cancelled)
entitlement.status:   active → expired | revoked | exhausted
watermarked_copy:     generating → ready | failed
```

## 환경

- `spring.flyway.baseline-on-migrate`는 기본 `false`, `FLYWAY_BASELINE_ON_MIGRATE=true` 명시 opt-in으로만 활성화(임의 DB에서 앱 시작만으로 스키마 변경 방지). `baseline-version=0`으로 비어 있지 않은 dev DB에도 V1부터 적용.
- Boot 4 주의점: flyway autoconfigure는 `spring-boot-flyway` 모듈, autoconfigure 패키지는 `spring-boot.<tech>.autoconfigure`로 분리됨. `DataSourceAutoConfiguration`은 `org.springframework.boot.jdbc.autoconfigure`.

## 테스트/증빙 (2026-09-23)

- `SchemaMigrationTest` (Testcontainers postgres:17, 19건): 전 테이블·인덱스 존재, 사본 유니크·object_key 유니크·복합 FK(버전 실존·상품 일치)·음수/초과 카운트·max_downloads·status/decision CHECK·event_id 유니크·buyer_id 형식·product+version 유니크 위반 차단, clean→migrate 재적용 성공 — 전부 GREEN
- `DatabaseUrlEnvTest` (10건): postgres:// 변환·postgres 별칭·명시값 우선·미설정/공백/mysql 스킴/호스트 없음 무시·쿼리스트링·기본 포트·비밀번호 없는 userinfo — GREEN
- 원격 dev DB(dev.devfor.link)에서 V1 실적 적용: 8개 테이블 생성 확인, 앱 기동 로그 `Successfully applied 1 migration`, health의 `db`/`minio` 컴포넌트 UP

## 한계

- Flyway Community는 down 마이그레이션 없음 — 롤백 검증은 `clean→migrate` 재적용으로 대체(테스트에서만, cleanDisabled 운영 기본값 유지)
- JPA 엔티티 미도입 — 시드/비즈니스 로직 필요 시점(M0-2+)에 추가
