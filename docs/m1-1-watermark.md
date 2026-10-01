# M1-1 · PDFBox 페이지별 추적 워터마크

## 목표(Plane 이슈 기준)

- Asset 원본을 읽어 OrderItem별 불투명 traceId(개인정보 비포함)와 구매일을 모든 페이지에 반투명 표시
- 페이지 박스·회전·가로형을 고려해 오선지/음표를 가리지 않는 푸터 여백에 배치
- 출력은 별도 파일, 원본 바이트 불변 / 페이지 수·방향·인쇄·열림 상태 유지
- 다른 주문은 다른 ID, 같은 주문은 동일 ID

## 구현

`watermark/WatermarkService.java`

- `apply(byte[] original, String traceId, LocalDate purchasedAt[, Anchor])` → 새 PDF 바이트
- traceId 검증: `[A-Za-z0-9][A-Za-z0-9._-]{3,63}` — `@`, 공백, 한글 등 PII가 들어갈 수 있는 입력은 거부
- 표시 문자열: `{traceId}  |  {yyyy-MM-dd}`, Helvetica 7.5pt, 회색, 알파 0.35
- 배치: 각 페이지 cropBox 기준 **시각적 푸터**(하단 14pt). `/Rotate`가 있는 페이지는
  컨텐츠 스트림에 회전별 CTM(`Matrix.getRotateInstance`)을 적용해 "보이는 하단"에 그린다:
  - 90° → `rotate(90°)` + translate `(llx+w, lly)`
  - 180° → `rotate(180°)` + translate `(llx+w, lly+h)`
  - 270° → `rotate(270°)` + translate `(llx, lly+h)`
- 앵커: `FOOTER_CENTER`(기본)/`FOOTER_RIGHT` — 매니페스트의 `watermarkAnchor`와 대응
- 실패(깨진 PDF 등)는 예외로 전파 — 부분 산출물/실패 파일을 반환하지 않음

## 테스트/증빙

`watermark/WatermarkServiceTest.java` — 샘플 7종 × 파라미터화 + 합성 엣지 케이스 (총 22건):

- **텍스트 추출**: 모든 페이지에서 traceId + 구매일 추출됨, 페이지 수/회전/미디어박스 보존, 암호화 없음
- **렌더 비교**(72dpi): 원본 vs 사본 — 하단 6% 밴드만 픽셀 차이(>50px로 가독량 확보), 본문(40~80%)은 픽셀 단위 동일.
  회전 페이지도 렌더러가 /Rotate를 적용한 뒤의 하단에 찍히는지를 검증
- **반투명 검증**: 워터마크 스트립(하단 3%)의 최소 휘도가 80~245 사이 — 불투명 잉크가 아님을 픽셀로 확인
- **앵커**: 매니페스트의 `watermarkAnchor`를 테스트가 그대로 적용. footer-right는 우측 30%만 차이·좌측 50% 무차이
- **엣지**: /Rotate 270°, cropBox 원점이 (0,0)이 아닌 페이지(비(0)영점에서도 시각 푸터), 빈 문서 거부, null anchor 거부
- **주문 분리**: A/B 다른 ID → 다른 텍스트, 같은 ID 재적용 → 동일 텍스트
- **입력 방어**: 공백/이메일/한글 traceId 거부, 깨진 PDF는 IOException 전파
- 원본 배열의 sha256이 호출 전후 동일(바이트 불변)

리뷰(codex·cursor-agent) 반영: rotation=0일 때 cropBox 원점 translate 누락 수정,
270°/비영점 cropBox/빈 문서/알파/앵커 픽셀 검증 추가.

수동 시각 검수 체크리스트는 M1-3 보고서 작업 시 사본 렌더 이미지와 함께 진행.

## 한계/다음 단계

- 사본 생성 주체(주문 항목 → traceId 발급 → MinIO 저장)는 M1-2
- 폰트는 Helvetica 고정 — 한글 traceId는 허용하지 않으므로 문제없음
- 알파/크기/여백 값은 데모용 상수. 실 악보 대상 튜닝은 실 파일 없이 불가(MVP 범위 밖)

### 중앙 대형 워터마크 + QR (추가 요구)

- **중앙**: traceId를 42pt·45° 대각선·비불투명 알파 0.12로 페이지 중심에 배치 —
  '희미하지만 존재하는' 추적 표시. `/Rotate`/cropBox 시각 좌표계를 그대로 적용
- **QR**: 우하단(하단 12pt, 44pt)에 `SCOREPDF:{traceId}` 페이로드의 QR —
  zxing-core로 생성, 알파 0.85로 스캔 대비 확보. 페이로드는 불투명 식별자만
  (구매자 정보·URL 미포함)
- **기존 푸터 라인**(`traceId | 구매일`, 7.5pt)은 유지 — 텍스트 추출 검증 경로
- **품질 검증 변경**: `PdfQualityVerifier`의 본문 규칙을 '픽셀 무변경'에서
  '강한 변경(채널 diff ≥60) 없음'으로 — 희미한 중앙 워터마크가 의도적으로
  본문에 찍히므로, 음표 훼손이 없음을 strong-diff 0으로 검증

### 사본 권한 정책 — Standard Protection (2026-10-01)

- 사본 PDF에 권한 제한을 건다(`watermark/CopyProtection.apply`):
  복사·텍스트/이미지 추출·문서 수정·조립·폼/주석 변경 **차단**,
  인쇄(고충실도 포함) **허용** — 악보 출력이 정상 사용 경로이기 때문
- 사용자 암호는 공백(비밀번호 없이 열림), 소유자 암호는 무작위 UUID —
  사본은 불변 산출물이라 권한 해제 경로를 두지 않는다
- `PdfQualityVerifier`가 사본의 권한 플래그를 검증한다 —
  암호화 없음·추출/수정 허용·인쇄 차단이면 실패
- **주의**: PDF 권한 플래그는 준수 리더에서만 강제되는 표준 방지선이다.
  결정된 공격자는 우회 가능 — 워터마크(traceId·QR)·파일명 추적과 함께 쓰는
  억지 수단으로 본다
