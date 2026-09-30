package com.wishket.scoredemo.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * M3-2: 보안 회귀 부정 테스트 묶음.
 * 미인증/역할 경계/IDOR/객체 키 추측/CORS·비밀 누출을 한 클래스에서 반복 실행한다.
 * 개별 시나리오 상세는 AuthzIntegrationTest·DownloadServiceTest에도 존재한다.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "score.experiments.enabled=true")
@AutoConfigureTestRestTemplate
class SecurityRegressionTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17-alpine");

    @org.springframework.boot.test.web.server.LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.wishket.scoredemo.copies.CopyService copies;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    software.amazon.awssdk.services.s3.S3Client s3;

    private TestRestTemplate rest() {
        return new TestRestTemplate();
    }

    long orderA;
    long orderB;
    long itemA;
    long itemB;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM download_attempt");
        jdbc.update("DELETE FROM copy_attempt");
        jdbc.update("DELETE FROM entitlement");
        jdbc.update("DELETE FROM watermarked_copy");
        jdbc.update("DELETE FROM order_item");
        jdbc.update("DELETE FROM orders");
        jdbc.update("DELETE FROM asset");
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                + "VALUES ('prod-score-001', 'originals/a.pdf', 1, 'sha')");
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                + "VALUES ('prod-score-002', 'originals/b.pdf', 1, 'sha')");
        orderA = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES ('buyer-a', 'paid') RETURNING id",
                Long.class);
        orderB = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES ('buyer-b', 'paid') RETURNING id",
                Long.class);
        itemA = jdbc.queryForObject(
                "INSERT INTO order_item(order_id, product_id) VALUES (?, 'prod-score-001') RETURNING id",
                Long.class, orderA);
        itemB = jdbc.queryForObject(
                "INSERT INTO order_item(order_id, product_id) VALUES (?, 'prod-score-002') RETURNING id",
                Long.class, orderB);
    }

    private String login(String username, String password) {
        var res = rest().postForEntity("http://localhost:" + port + "/api/auth/login",
                Map.of("username", username, "password", password), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        String cookie = res.getHeaders().get(HttpHeaders.SET_COOKIE).get(0);
        assertThat(cookie).contains("HttpOnly").contains("SameSite=Strict");
        return cookie.split(";")[0];
    }

    private HttpHeaders cookies(String cookie) {
        var h = new HttpHeaders();
        h.add(HttpHeaders.COOKIE, cookie);
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    private org.springframework.http.ResponseEntity<Map> req(HttpMethod m,
            String path, String cookie) {
        return rest().exchange("http://localhost:" + port + path, m,
                new HttpEntity<>(cookie == null ? new HttpHeaders() : cookies(cookie)),
                Map.class);
    }

    @Test
    void unauthenticatedSurfaceIsFullyRejected() {
        // 데이터·관리자·실험 경로 전부 401 — 정적 셸만 공개
        assertThat(req(HttpMethod.GET, "/api/orders", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(req(HttpMethod.GET, "/api/orders/" + orderA, null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(req(HttpMethod.GET, "/api/orders/" + orderA + "/items/" + itemA
                + "/download", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(req(HttpMethod.GET, "/api/admin/orders", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(req(HttpMethod.GET, "/api/admin/orders/" + orderA, null)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(req(HttpMethod.POST, "/api/admin/events", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(req(HttpMethod.POST, "/api/admin/experiments/presign", null)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(req(HttpMethod.POST, "/api/admin/copies/" + itemA + "/reprocess",
                null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(req(HttpMethod.GET, "/api/me", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        // 공개 표면은 정적 셸과 로그인뿐
        assertThat(rest().getForEntity("http://localhost:" + port + "/",
                String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void buyerCannotReachAnyAdminEndpoint() {
        String buyer = login("buyer-a", "buyer-a-demo-pw");
        for (String path : List.of("/api/admin/orders",
                "/api/admin/orders/" + orderA)) {
            assertThat(req(HttpMethod.GET, path, buyer).getStatusCode())
                    .as("GET " + path).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(req(HttpMethod.POST, "/api/admin/events", buyer).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(req(HttpMethod.POST, "/api/admin/experiments/presign", buyer)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(req(HttpMethod.POST, "/api/admin/copies/" + itemA + "/reprocess",
                buyer).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void idorIsDeniedBothWaysAndOnDownload() {
        String a = login("buyer-a", "buyer-a-demo-pw");
        String b = login("buyer-b", "buyer-b-demo-pw");
        // 주문 상세 IDOR — 존재 여부를 새지 않도록 404
        assertThat(req(HttpMethod.GET, "/api/orders/" + orderB, a).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(req(HttpMethod.GET, "/api/orders/" + orderA, b).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        // 다운로드 IDOR — 타인 항목, 내 주문+남의 항목 조합 모두 404
        assertThat(req(HttpMethod.GET, "/api/orders/" + orderB + "/items/" + itemB
                + "/download", a).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(req(HttpMethod.GET, "/api/orders/" + orderA + "/items/" + itemB
                + "/download", a).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // 존재하지 않는 항목도 404 — 구분되지 않는다
        assertThat(req(HttpMethod.GET, "/api/orders/" + orderA + "/items/999999"
                + "/download", a).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void objectKeyGuessingFindsNoRoute() {
        // 객체 키를 알아도 그걸로 객체를 얻는 경로가 없다 —
        // 인증된 요청에도 핸들러가 없어 반드시 404
        String a = login("buyer-a", "buyer-a-demo-pw");
        for (String path : List.of(
                "/api/objects/copies/" + java.util.UUID.randomUUID() + ".pdf",
                "/api/files/originals/a.pdf",
                "/copies/" + java.util.UUID.randomUUID() + ".pdf",
                "/originals/a.pdf")) {
            assertThat(req(HttpMethod.GET, path, a).getStatusCode())
                    .as(path).isEqualTo(HttpStatus.NOT_FOUND);
        }
    }

    @Test
    void noSecretsOrStorageIdentifiersInResponses() {
        String a = login("buyer-a", "buyer-a-demo-pw");
        String op = login("operator", "operator-demo-pw");
        var badLogin = rest().postForEntity(
                "http://localhost:" + port + "/api/auth/login",
                Map.of("username", "buyer-a", "password", "wrong-pw"),
                String.class);
        assertThat(badLogin.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        var bodies = List.of(
                rest().postForEntity("http://localhost:" + port + "/api/auth/login",
                        Map.of("username", "buyer-a", "password", "buyer-a-demo-pw"),
                        String.class).getBody(),
                java.util.Objects.requireNonNullElse(badLogin.getBody(), ""),
                req(HttpMethod.GET, "/api/orders", a, String.class).getBody(),
                req(HttpMethod.GET, "/api/orders/" + orderA, a, String.class).getBody(),
                req(HttpMethod.GET, "/api/admin/orders/" + orderA, op, String.class)
                        .getBody(),
                req(HttpMethod.GET, "/api/me", a, String.class).getBody());
        for (String body : bodies) {
            assertThat(body).as("응답에 비밀·스토리지 식별자 없음")
                    .doesNotContain("password").doesNotContain("demo-pw")
                    .doesNotContain("score-demo-originals")
                    .doesNotContain("score-demo-copies")
                    .doesNotContain("originals/").doesNotContain("copies/")
                    .doesNotContain("object_key").doesNotContain("objectKey");
        }
        // 사본 객체 키는 무작위 UUID — 구매자/상품 식별자를 포함하지 않는다
        // (형식 자체는 CopyServiceTest에서 검증)
    }

    @Test
    void corsIsNotPermissive() {
        // CORS 미설정 — 교차 출처 preflight에 허용 헤더를 내주지 않는다
        var preflight = new HttpHeaders();
        preflight.setOrigin("https://evil.example");
        preflight.add("Access-Control-Request-Method", "GET");
        preflight.add("Access-Control-Request-Headers", "cookie");
        var res = rest().exchange("http://localhost:" + port + "/api/orders",
                HttpMethod.OPTIONS, new HttpEntity<>(preflight), String.class);
        assertThat(res.getHeaders().getFirst("Access-Control-Allow-Origin"))
                .isNull();
        assertThat(res.getHeaders().getFirst("Access-Control-Allow-Credentials"))
                .isNull();

        // SameSite=Strict 쿠키라 cross-site POST는 세션 쿠키를 동반하지 않는다 —
        // 추가 방어로 앱 필터도 Sec-Fetch-Site: cross-site 상태변경을 거부한다
        var headers = new HttpHeaders();
        headers.add("Sec-Fetch-Site", "cross-site");
        headers.add(HttpHeaders.COOKIE, login("operator", "operator-demo-pw"));
        headers.setContentType(MediaType.APPLICATION_JSON);
        var forged = rest().exchange("http://localhost:" + port + "/api/admin/events",
                HttpMethod.POST, new HttpEntity<>(Map.of("eventId", "x",
                        "type", "payment.approved", "orderId", orderA), headers),
                Map.class);
        assertThat(forged.getStatusCode()).isIn(HttpStatus.FORBIDDEN,
                HttpStatus.UNAUTHORIZED);
    }

    @Test
    void loginRotatesSessionId() {
        // 세션 고정: 기존 세션을 들고 재로그인하면 ID가 회전하고
        // 회전 전 ID로는 더 이상 인증되지 않는다
        String first = login("buyer-a", "buyer-a-demo-pw");
        var headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, first);
        headers.setContentType(MediaType.APPLICATION_JSON);
        var relogin = rest().exchange(
                "http://localhost:" + port + "/api/auth/login", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", "buyer-a",
                        "password", "buyer-a-demo-pw"), headers),
                String.class);
        assertThat(relogin.getStatusCode()).isEqualTo(HttpStatus.OK);
        String rotated = relogin.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertThat(rotated).contains("JSESSIONID");
        assertThat(rotated.split(";")[0]).isNotEqualTo(first);
        // 회전 전 세션 ID로는 보호 자원에 접근할 수 없다
        assertThat(req(HttpMethod.GET, "/api/orders", first)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void appJsEscapesEveryDataInterpolation() throws Exception {
        // 정적 회귀 검사 — 데모 UI는 서버 값을 innerHTML로 렌더한다.
        // ${} 보간에 esc()를 빼먹으면 저장형 XSS가 되므로, esc() 없는 보간은
        // 숫자 필드나 로컬 조립 HTML 조각만 허용한다.
        var src = new String(
                new org.springframework.core.io.ClassPathResource("static/app.js")
                        .getInputStream().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
        assertThat(src).contains("const esc = (");
        var allowedBare = java.util.Set.of(
                // 숫자 DB 필드·HTTP 상태 코드 — 마크업을 만들 수 없다
                "o.id", "it.id", "it.copy.assetVersion", "itemId", "orderId",
                "e.maxDownloads", "e.remainingDownloads", "r._status",
                "res.status",
                // 거부 코드는 서버 enum — textContent 전용 위치에서만 사용
                "DECISION_LABEL[code] || code",
                // esc()로 이미 조립된 로컬 HTML 조각
                "copy", "ent", "table", "rows", "copyRows", "actionHtml",
                // 현재 UI의 숫자·불리언·고정 문구 및 esc/badge를 거친 조립 HTML
                "statusTone(value)", "admin ? `${esc(order.buyerId)",
                "badge(order.status)", "admin ? `구매자 ${esc(order.buyerId)",
                "order.items.length", "productIds.length - 1", "roleLabel", "orders.length",
                "encodeURIComponent(orderId)", "result.status",
                "detailHead(order)", "order.items.map((item) => {",
                "entitlement.maxDownloads", "badge(item.copyStatus)",
                "entitlement ? badge(entitlementDisplayStatus(entitlement)) : '권한 없음'",
                "allowed ? '' : 'secondary'",
                "allowed ? 'PDF 다운로드 ↗' : '거부 결과 확인 ↗'",
                "allowed ? '' : '<p class=\"notice\">다운로드는 제한됩니다. 버튼을 누르면 서버의 거부 사유를 확인할 수 있습니다.</p>'",
                "feedback.itemId", "feedback.ok ? 'ok' : 'error'",
                "encodeURIComponent(itemId)", "response.status",
                "detailHead(order, true)",
                // Intl 고정 형식 출력(YYYY-MM-DD / HH:mm:ss) — 마크업 불가
                "KST_DATE.format(d)", "KST_TIME.format(d)",
                "attempt.retryable ? '재시도 가능' : '재시도 불가'",
                "badge(item.copy?.status)",
                "entitlement ? `${esc(entitlement.remainingDownloads)",
                "item.copy ? `v${esc(item.copy.assetVersion)",
                "attempts.length", "copyAttempts.length",
                "rows ? `<div class=\"table-scroll\"><table><thead><tr><th scope=\"col\">시각</th><th scope=\"col\">결정</th><th scope=\"col\">사유</th></tr></thead><tbody>${rows",
                "copyRows ? `<div class=\"table-scroll\"><table><thead><tr><th scope=\"col\">시각</th><th scope=\"col\">단계</th><th scope=\"col\">오류 코드</th><th scope=\"col\">재시도</th></tr></thead><tbody>${copyRows");
        var bare = new java.util.ArrayList<String>();
        var m = java.util.regex.Pattern.compile("\\$\\{([^}]*)\\}").matcher(src);
        while (m.find()) {
            var expr = m.group(1).trim();
            if (!expr.startsWith("esc(")) {
                bare.add(expr);
            }
        }
        assertThat(bare).allSatisfy(expr -> assertThat(
                allowedBare.contains(expr)
                        || expr.startsWith("order.items.map((item) => {"))
                .as("esc() 없는 보간 표현: " + expr).isTrue());
    }

    private org.springframework.http.ResponseEntity<String> req(HttpMethod m,
            String path, String cookie, Class<String> type) {
        return rest().exchange("http://localhost:" + port + path, m,
                new HttpEntity<>(cookie == null ? new HttpHeaders() : cookies(cookie)),
                type);
    }
}
