# M1-4 · 비지원·위험 PDF 입력 정책과 안전한 실패

## 목표(Plane 이슈 기준)

- 암호화·디지털서명·손상·초대형·비PDF 입력을 사전 감지하고 보수적으로 거부
- 스트림/자원 정리, 크기 제한(입력 크기 + 디코딩 후 크기)
- 비지원 파일은 명확한 코드로 거부, 원본·권한·카운트 오염 없음
- 기존 서명을 몰래 깨뜨린 결과를 성공으로 내지 않음

## 구현

`quality/PdfInputGuard.java` — `check(byte[])` (M1-1 `WatermarkService.apply` 진입 시 호출)

| 판정 | Reason | 검사 |
|---|---|---|
| 빈 입력 | `EMPTY` | null/0바이트 (`apply(null)`도 가드로 통일) |
| 초대형 | `TOO_LARGE` | 입력 `> 50MB`(기본값, 생성자로 조정 가능) |
| 초대형 | `TOO_LARGE` | 페이지 콘텐츠 **디코딩 후** `> 64MB` — 압축 해제 폭탄 방어 |
| 비PDF | `NOT_PDF` | `%PDF-` 매직을 처음 1024B 안에서 스캔(사양상 허용된 선행 바이트) |
| 손상 | `CORRUPT` | `Loader.loadPDF` 실패, 페이지 0 |
| 암호화 | `ENCRYPTED` | `isEncrypted()` 또는 `InvalidPasswordException` |
| 서명 | `SIGNED` | `getLastSignatureDictionary() != null` **또는** 서명 필드 존재(미서명 필드도 보수적 거부) |
| 페이지 손상 | `PAGE_CORRUPT` | MediaBox 접근 실패, 콘텐츠 스트림 디코딩/텍스트 파싱 실패 |

- `PdfRejectedException extends IOException` + `Reason` — HTTP 4xx 매핑은 API 계층(M2)에서 코드로 변환
- 크기 상한은 생성자에서 양수 검증(`<= 0` → `IllegalArgumentException`)
- 콘텐츠 스트림은 `readAllBytes()`가 아니라 8KB 청크 루프로 읽으며 디코딩 바이트를 계측 — 상한 초과 즉시 거부
- 모든 문서/스트림은 try-with-resources로 닫음. 임시파일 미사용(인메모리 바이트만)
- `WatermarkService.apply`는 가드 통과 후에만 처리 → 거부 시 사본 생성·DB·스토리지에 아무 상태도 남지 않음
  (CopyService의 generating 행도 실패 경로에서 함께 정리됨 — M1-2의 정리 로직 재사용)

## 알려진 한계

- PDFBox는 관대한 파서라 콘텐츠 수준의 미세 손상(깨진 연산자, 부분 스트림)은 경고 후 계속 진행한다.
  페이지 단위 검사는 **구조적** 손상(MediaBox/스트림 디코딩/파싱 예외)만 잡는다.
  콘텐츠 품질 문제는 M1-3 품질 검증(렌더 비교)이 이중 방어선 역할을 한다.
- 서명 PDF는 거부만 한다(서명 보존 워터마크는 MVP 범위 밖). 서명 필드가 빈 껍데기여도 거부 — 보수적 정책.
- 디코딩 상한(64MB)은 콘텐츠 스트림 기준. 폰트/이미지 등 다른 임베디드 스트림은 PDFBox가 필요 시 디코딩하므로
  이론적으로는 입력 크기 대비 큰 메모리가 쓰일 수 있으나, 50MB 입력 상한과 함께 MVP 수준의 방어로 충분하다고 판단.

## 테스트/증빙

`quality/PdfInputGuardTest.java` (총 19건):

- 샘플 7종 전부 통과(정상 입력 회귀)
- 0바이트/null → EMPTY, 매직보다 짧은 입력(2B) → 크래시 없이 NOT_PDF
- 비PDF 바이트 → NOT_PDF, `%PDF-` 매직만 있는 쓰레기 → CORRUPT
- `%PDF-` 헤더 앞 100B 선행 바이트 있는 정상 PDF → 통과(사양 범위)
- 입력 크기 상한(테스트용 1KB 제한) → TOO_LARGE
- 디코딩 콘텐츠 상한(테스트용 1KB 제한) → TOO_LARGE(압축 해제 폭탄 방어)
- 소유자/사용자 비밀번호로 보호된 PDF → ENCRYPTED
- 서명 딕셔너리 부착 PDF → SIGNED, 미서명 서명 필드 PDF → SIGNED (보수적)
- 페이지 트리/객체 구간 파괴 파일 → CORRUPT 또는 PAGE_CORRUPT로 거부
- 페이지 0 PDF → CORRUPT
- `maxBytes`/`maxDecodedStreamBytes` ≤ 0 → IllegalArgumentException
- `WatermarkService.apply`가 NOT_PDF/null 입력을 가드 예외로 거부하는 통합 케이스
