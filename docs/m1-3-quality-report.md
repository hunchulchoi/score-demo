# M1-3 · PDF 품질·무결성 자동 검증과 샘플 보고서

## 목표(Plane 이슈 기준)

- 워터마크 전후 PDF 열림, 페이지 수, 크기/회전, 텍스트 traceId 포함, sha256, 렌더 이미지 비교를 자동화
- 샘플별 사람이 확인할 수 있는 전/후 이미지 + 판정표 생성
- 누락·손상 PDF는 실패 처리. 자동 점검이 시각 가독성을 100% 보증한다고 주장하지 않음

## 구현

`quality/PdfQualityVerifier.java`

- `verify(entry, original, stamped, traceId)` → `SampleResult{ok, failures[], pages[]}`
- 검증 항목:
  - 원본/사본 열림(Loader), 사본 비암호화
  - 원본 sha256 ↔ 매니페스트 대조, 원본↔매니페스트·원본↔사본 페이지 수 상호 비교
  - 페이지별 회전·MediaBox 크기가 **원본 페이지와** 매니페스트 양쪽과 일치
  - 페이지별 추출 텍스트에 traceId 포함
  - 72dpi 렌더 비교: 하단 6%(푸터) diff ≥50px(워터마크 존재), 본문 40~80% diff = 0(내용 무결성), 렌더 크기 불일치는 별도 실패 사유
- 실패는 예외가 아니라 `failures` 목록으로 수집 → 호출자가 판정만 보면 됨

`quality/QualityReportGenerator.java`

- `generate(outDir[, entries])`: 매니페스트 7종 전부에 대해
  - 샘플별 처리는 try/catch로 격리 — 읽기/워터마크/렌더 실패도 FAIL 행으로 수집하고 계속 진행
  1. `WatermarkService.apply`로 사본 생성(traceId = `TRC-QA-{productId}`, 매니페스트 앵커 적용)
  2. `PdfQualityVerifier.verify`
  3. 전 페이지 before/after PNG(96dpi) 출력
  4. `report.json`(전체 결과) + `report.md`(판정표 + 이미지 링크) 출력
- report.md에는 "자동 점검은 시각적 가독성을 100% 보증하지 않는다 — 사람 확인 필요" 고지 포함

## 산출물

`./gradlew test --tests PdfQualityVerifierTest` 실행 시 `build/reports/quality/`에 재생성:

- `report.md` — 샘플별 PASS/FAIL 판정표 + 실패 사유 + 전/후 이미지 링크
- `report.json` — 페이지별 검증 상세(기계 판독용)
- `{productId}-p{n}-before.png` / `-after.png` — 13페이지 전부

현재 판정: 7종 전부 PASS. 회전 샘플(prod-score-004) 육안 확인 — 워터마크가 시각 푸터 중앙에 반투명 표시되고 오선 미침범.

## 테스트/증빙

`quality/PdfQualityVerifierTest.java` (총 17건):

- 샘플 7종 × 정상 사본 → ok + 페이지별 결과 + sha256 쌍 기록
- 절단된 사본/원본 → 실패(예외 없이 failures 반환)
- 워터마크 없는 "사본" → 실패(traceId 없음)
- 페이지 하나 제거된 사본 → 실패(페이지 수 불일치)
- 다른 traceId로 찍힌 사본 → 실패
- 매니페스트 sha256 변조 → 실패
- 회전 변조 사본 → 실패(원본↔사본 비교)
- 본문 영역 픽셀 변조 → 실패(본문 픽셀 변경)
- 누락 샘플 파일 → 보고서 중단 없이 FAIL 행
- 보고서 산출물 존재(report.md/json, 전 페이지 PNG, 가독성 고지 문구 포함)

리뷰(codex·cursor-agent) 반영: 원본↔사본 전후 비교, 매니페스트 sha 대조,
렌더 크기 불일치 분리, 생성기 샘플별 실패 격리, 판정표 전 페이지 링크.

## 한계

- 시각 가독성(악보 위 워터마크 간섭, 대비)은 사람 검수 대상 — report.md의 전/후 이미지로 수행
- 픽셀 비교는 72dpi 렌더 기준 — 인쇄 해상도 품질은 별도 확인 필요
