# M0-2 — 합성 악보 PDF와 private 객체 시드

이슈: SCOREPDF-2 `[M0-2] 합성 악보 PDF와 private 객체 시드`

## 산출물

- `src/main/resources/samples/` — 합성 악보 PDF 7종 + `manifest.json` (레포 커밋, 라이선스 문제 없는 벡터 오선보/음표/패턴 이미지만 포함)
- `seed/SamplePdfGenerator` — `./gradlew generateSamples`로 샘플+매니페스트 재생성
- `seed/SampleManifest` — manifest 로더 (productId·objectKey·version·sha256·페이지별 크기/회전·watermarkAnchor)
- `seed/SeedService` — private originals 버킷 업로드 + `asset` 매핑. 멱등
- `seed/SeedRunner` — `SEED_ENABLED=true`일 때 기동 시 시드 실행

## 샘플 변형 (7종)

| 파일 | 변형 |
|---|---|
| etude-single.pdf | 단일 페이지 세로 A4 |
| sonata-multi.pdf | 3페이지 세로 A4 |
| march-landscape.pdf | 가로 A4 2페이지 |
| waltz-rotated.pdf | 페이지별 회전 90°/180° |
| cover-with-image.pdf | 텍스트+이미지 혼합 |
| letter-size.pdf | Letter 크기 |
| mixed-sizes.pdf | 페이지마다 다른 크기(2p 가로) |

각 페이지 푸터의 `anchor=...` 마커는 워터마크가 실제로 놓일 시각 앵커 위치를
표시한다(footer-center→중앙, footer-right→우측, 회전 페이지도 시각 푸터 기준).
(2026-10-01 수정 — 기존에는 모든 샘플이 좌하단 고정이라 선언 앵커와 불일치)

## 멱등성·일관성

- 객체: `headObject`로 존재 확인 → `x-amz-meta-sha256` 메타데이터가 manifest sha와 같으면 스킵, 다르면(또는 메타데이터 없으면) 실패 — 조용한 불일치 방지
- 레코드: `INSERT ... ON CONFLICT (product_id, version) DO NOTHING` + 충돌 시 기존 `original_key`/`checksum` 비교 — 다르면 실패
- manifest의 sha256과 실제 파일 바이트를 시드 시점에 재검증 — 불일치 시 업로드 전 즉시 실패
- 부분 실패는 허용하되 재실행 시 수렴(업로드된 것은 스킵, 실패 지점부터 재시도)

## 테스트/증빙 (2026-09-23)

- `SampleManifestTest` (4건): 5~10종·productId/objectKey 유니크·objectKey 개인정보 무 포함, 단일/다중/회전/가로/Letter/혼합크기/footer-right 변형, 이미지 XObject 실존, manifest sha256·페이지·크기·회전 = PDF 실측 일치
- `SeedServiceTest` (Testcontainers + 상태 추적 S3 mock, 7건): 첫 시드·재시드 멱등, manifest 불일치 abort, 기존 객체/asset 불일치 실패, 객체만 있을 때 비대칭 복구, putObject 실패 전파+부분 상태, headObject non-404 전파, 샘플 파일 누락 실패
- `SamplePdfGeneratorTest` (1건): 임시 디렉토리에 신선 생성 후 PDF 유효성(혼합 크기·회전·이미지) 검증
- `SampleAnchorMarkerTest` (7건, 2026-10-01 추가): 모든 페이지의 `anchor=` 마커가 시각 푸터의 선언 앵커 위치에 있는지 회전 보정 좌표(dirAdj)로 검증
- 원격 dev 인프라 실증: 기동 로그 `seed 완료: 업로드 7, asset 신규 7` → 재기동 시 `스킵 7, asset 신규 0`. asset 테이블 7행, 버킷에 `originals/*.pdf` 7개, 익명 GET/LIST 403

## 운영 — 샘플 재생성 커밋 시 기존 배포 환경 복구 (2026-10-01 장애 기록)

`generateSamples`로 샘플을 재생성해 커밋하면 manifest sha256이 바뀐다. 이미
구버전으로 시드된 배포 환경은 기동 시 `기존 객체 체크섬 불일치` →
`기존 asset 레코드 불일치`로 부팅이 실패하고, Sablier가 재기동을 반복하는
크래시 루프에 빠진다 (score-demo.devfor.link 2026-10-01 사례).

복구 절차 — 새 manifest 기준으로 MinIO 객체와 DB를 동기화:

```bash
# 1. 배포 이미지에서 새 샘플 추출 (또는 커밋된 src/main/resources/samples 사용)
cid=$(docker create score-demo-api:latest)
docker cp $cid:/app/app.jar app.jar && docker rm $cid
unzip -o -q app.jar -d jar 'BOOT-INF/classes/samples/*'

# 2. MinIO 객체 교체 — sha256 사용자 메타데이터를 반드시 함께 설정
docker cp jar/BOOT-INF/classes/samples minio:/tmp/samples-new
docker exec minio sh -c 'mc cp --attr "Content-Type=application/pdf;sha256=<manifest의 sha>" \
  /tmp/samples-new/samples/<file>.pdf local/score-demo-originals/originals/<file>.pdf'

# 3. asset 체크섬 갱신 — version=1 유지(FK 보존), DELETE 금지
docker exec postgres psql -U postgres -d score-demo -c \
  "UPDATE asset SET checksum='<새 sha>' WHERE product_id='<pid>' AND version=1;"

# 4. 기동 확인 — 로그에 `seed 완료: 스킵 7` 이 떠야 정상
docker start score-demo-api-1 && docker logs -f score-demo-api-1
```

근본적 예방이 필요하면 샘플 변경 시 manifest의 `objectKey`(예: `originals/v2/…`)
또는 `version`을 범프해 신규 키/행으로 시드되게 한다 — 기존 객체와 충돌하지 않는다.

## 한계

- PDF 생성 바이트는 실행 간 비결정적(PDF 문서 ID 등) — 샘플은 레포에 커밋된 산출물이 진실이며 manifest가 그것을 고정한다
- 워터마크 위치 앵커는 선언값 — 실제 적용·검증은 M1
- 원본 불변성은 객체를 교체하지 않는 시드 정책으로 보장(워터마크 사본은 별도 버킷)
