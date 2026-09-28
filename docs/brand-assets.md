# SCOREPDF 로고와 파비콘

## 산출물

- `src/main/resources/static/logo.svg`: 헤더용 가로 로고. 악보 페이지와 음표 심볼에 SCOREPDF 워드마크를 결합했다.
- `src/main/resources/static/favicon.svg`: 같은 심볼을 정사각형 아이콘으로 제공한다.

두 파일은 SVG이므로 화면 배율에 따라 선명하게 표시된다. 2026-09-28 테마 변경으로 심볼의 바탕을 차콜(`#2b2b2e`), 음표를 앰버(`#f5a524`)로 바꾸고 워드마크도 같은 색상 체계에 맞췄다. 외부 글꼴이나 이미지 요청은 추가하지 않았다.

## 적용

`index.html`의 헤더 로고와 `<link rel="icon">`이 로컬 SVG를 참조한다. 로그인 전에도 보이도록 `SecurityConfig`의 공개 정적 경로에 `/logo.svg`와 `/favicon.svg`를 추가했다. 주문·다운로드 API의 인증 규칙은 그대로 유지된다.

## 확인

- `node --test tests/ui.test.cjs`: 7개 통과. 로고·파비콘 참조, 파일 존재와 공개 경로를 확인했다.
- `./gradlew testClasses --quiet`: Java 소스와 통합 테스트 컴파일 통과.
- 두 SVG의 XML 파싱 통과. Quick Look에서 로고와 16px·32px 파비콘 미리보기를 확인했다.
- Docker 데몬이 없어 Testcontainers 기반 HTTP 통합 테스트는 실행하지 못했다. `AuthzIntegrationTest`에 두 SVG의 비인증 200 응답 단언을 추가했다.
