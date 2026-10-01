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
 * M0-4 인증/인가 통합 테스트:
 * 미인증 거부, buyer-A가 buyer-B 주문·운영자 API 접근 거부(IDOR), operator 분리.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "score.experiments.enabled=true")
@AutoConfigureTestRestTemplate
class AuthzIntegrationTest {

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

    // 매 요청마다 새 클라이언트 — 쿠키가 테스트 간 새지 않도록
    private TestRestTemplate rest() {
        return new TestRestTemplate();
    }

    long buyerAOrder;
    long buyerBOrder;

    @BeforeEach
    void seedDemoOrders() {
        jdbc.update("DELETE FROM cafe24_product_map");
        jdbc.update("DELETE FROM processed_event");
        jdbc.update("DELETE FROM download_attempt");
        jdbc.update("DELETE FROM entitlement");
        jdbc.update("DELETE FROM watermarked_copy");
        jdbc.update("DELETE FROM order_item");
        jdbc.update("DELETE FROM orders");
        jdbc.update("DELETE FROM asset");
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                + "VALUES ('prod-score-001', 'originals/a.pdf', 1, 'sha')");
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                + "VALUES ('prod-score-002', 'originals/b.pdf', 1, 'sha')");
        buyerAOrder = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES ('buyer-a', 'paid') RETURNING id",
                Long.class);
        buyerBOrder = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES ('buyer-b', 'paid') RETURNING id",
                Long.class);
        jdbc.update("INSERT INTO order_item(order_id, product_id) VALUES (?, 'prod-score-001')",
                buyerAOrder);
        jdbc.update("INSERT INTO order_item(order_id, product_id) VALUES (?, 'prod-score-002')",
                buyerBOrder);
    }

    private String login(String username, String password) {
        var res = rest().postForEntity("http://localhost:" + port + "/api/auth/login",
                Map.of("username", username, "password", password), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<String> cookies = res.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(cookies).isNotEmpty();
        String cookie = cookies.get(0);
        // 세션 쿠키는 HttpOnly + SameSite
        assertThat(cookie).contains("HttpOnly");
        assertThat(cookie).contains("SameSite=Strict");
        return cookie.split(";")[0];
    }

    private org.springframework.http.ResponseEntity<Map> get(String path, String cookie) {
        var headers = new HttpHeaders();
        if (cookie != null) {
            headers.add(HttpHeaders.COOKIE, cookie);
        }
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        return rest().exchange("http://localhost:" + port + path,
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }

    @Test
    void cafe24EndpointsAuthorization() {
        // 콜백은 공개지만 state 검증으로 400 (미인증 401 아님)
        var cb = rest().getForEntity(
                "http://localhost:" + port
                        + "/oauth/cafe24/callback?code=x&state=bogus",
                String.class);
        assertThat(cb.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // 관리 경로: 미인증 401, 구매자 403, 운영자 200
        assertThat(get("/api/admin/cafe24/status", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        String buyer = login("buyer-a", "buyer-a-demo-pw");
        assertThat(get("/api/admin/cafe24/status", buyer).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        String op = login("operator", "operator-demo-pw");
        var st = get("/api/admin/cafe24/status", op);
        assertThat(st.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(st.getBody().get("connected")).isEqualTo(false);

        // M4-2 상품 동기화 경로도 같은 인가 규칙
        assertThat(get("/api/admin/cafe24/products", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/admin/cafe24/products", buyer).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        var list = get("/api/admin/cafe24/products", op);
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(list.getBody()).containsKey("mappings");
        // POST도 미인증/구매자 차단
        var headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        assertThat(rest().exchange("http://localhost:" + port
                        + "/api/admin/cafe24/products/sync",
                HttpMethod.POST, new HttpEntity<>(headers), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        headers.add(HttpHeaders.COOKIE, buyer);
        assertThat(rest().exchange("http://localhost:" + port
                        + "/api/admin/cafe24/products/sync",
                HttpMethod.POST, new HttpEntity<>(headers), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rest().exchange("http://localhost:" + port
                        + "/api/admin/cafe24/products/cleanup",
                HttpMethod.POST, new HttpEntity<>(headers), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // M4-3: 주문 조회·웹훅 이력은 운영자 전용, 수신 엔드포인트는 공개
        assertThat(get("/api/admin/cafe24/webhooks", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/admin/cafe24/webhooks", buyer).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("/api/admin/cafe24/webhooks", op).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(get("/api/admin/cafe24/orders?start_date=2026-01-01&end_date=2026-01-02",
                buyer).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // 웹훅 POST는 미인증 공개 — mall_id 불일치/형식 오류만 거부
        var wh = new HttpHeaders();
        wh.setContentType(MediaType.APPLICATION_JSON);
        var res = rest().exchange("http://localhost:" + port
                        + "/api/cafe24/webhook/any-token",
                HttpMethod.POST,
                new HttpEntity<>("{\"event_no\":90025,\"resource\":"
                        + "{\"mall_id\":\"other\"}}", wh), Map.class);
        assertThat(res.getStatusCode()).isIn(HttpStatus.FORBIDDEN,
                HttpStatus.OK); // 다른 몰이면 403, 맞으면 recorded
    }

    @Test
    void cafe24DemoOverviewIsPublicAndOmitsAdminIdentifiers() {
        var overview = get("/api/demo/cafe24", null);
        assertThat(overview.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overview.getBody()).containsEntry("connected", false);
        assertThat(overview.getBody()).doesNotContainKeys(
                "mallId", "accessToken", "refreshToken");
        var products = (List<Map<String, Object>>) overview.getBody().get("products");
        assertThat(products).extracting(p -> p.get("productId"))
                .containsExactly("prod-score-001", "prod-score-002");
        assertThat(products).allSatisfy(p -> {
            assertThat(p).containsKeys("name", "assetVersion", "syncStatus");
            assertThat(p).doesNotContainKeys("externalKey", "productNo", "lastError");
        });

        assertThat(rest().getForEntity("http://localhost:" + port
                + "/cafe24.html", String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest().getForEntity("http://localhost:" + port
                + "/cafe24-demo.js", String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(get("/api/admin/cafe24/status", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void cafe24DemoOverviewExcludesOtherAssetsAndStaleMappings() {
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                + "VALUES ('aaa-live-product', 'originals/live.pdf', 1, 'sha')");
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                + "VALUES ('aab-live-product', 'originals/live-b.pdf', 1, 'sha')");
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                + "VALUES ('aac-live-product', 'originals/live-c.pdf', 1, 'sha')");
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                + "VALUES ('prod-score-001', 'originals/a-v2.pdf', 2, 'sha2')");
        jdbc.update("INSERT INTO cafe24_product_map(external_key, product_id, "
                + "asset_version, product_no, status, last_error) "
                + "VALUES ('DEMO-PROD-SCORE-001', 'prod-score-001', 1, 42, "
                + "'registered', 'private upstream error')");

        var overview = get("/api/demo/cafe24", null);
        assertThat(overview.getStatusCode()).isEqualTo(HttpStatus.OK);
        var products = (List<Map<String, Object>>) overview.getBody().get("products");
        assertThat(products).extracting(p -> p.get("productId"))
                .containsExactly("prod-score-001", "prod-score-002");
        assertThat(products.get(0)).containsEntry("assetVersion", 2)
                .containsEntry("syncStatus", "not_synced")
                .doesNotContainKeys("productNo", "lastError", "externalKey");
        assertThat(overview.getBody().toString())
                .doesNotContain("aaa-live-product", "private upstream error", "42");
    }

    @Test
    void unauthenticatedRequestsAreRejected() {
        assertThat(get("/api/orders", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/orders/1", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/admin/orders", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/me", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void wrongPasswordIsRejected() {
        var res = rest().postForEntity("http://localhost:" + port + "/api/auth/login",
                Map.of("username", "buyer-a", "password", "wrong"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void unknownUserIsRejected() {
        var res = rest().postForEntity("http://localhost:" + port + "/api/auth/login",
                Map.of("username", "ghost", "password", "x"), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void malformedLoginBodyIsNotServerError() {
        for (Map<String, String> body : List.of(
                Map.<String, String>of(), Map.of("username", "buyer-a"),
                Map.of("username", " ", "password", "x"))) {
            var res = rest().postForEntity("http://localhost:" + port + "/api/auth/login",
                    body, Map.class);
            assertThat(res.getStatusCode())
                    .as("body %s", body)
                    .isIn(HttpStatus.UNAUTHORIZED, HttpStatus.BAD_REQUEST);
        }
    }

    @Test
    void crossSiteStateChangingRequestIsRejected() {
        var headers = new HttpHeaders();
        headers.add("Sec-Fetch-Site", "cross-site");
        headers.setContentType(MediaType.APPLICATION_JSON);
        var res = rest().exchange("http://localhost:" + port + "/api/auth/login",
                HttpMethod.POST,
                new HttpEntity<>(Map.of("username", "buyer-a",
                        "password", "buyer-a-demo-pw"), headers), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void buyerSeesOnlyOwnOrders() {
        jdbc.update("INSERT INTO order_item(order_id, product_id) "
                + "VALUES (?, 'prod-score-002')", buyerAOrder);
        String cookie = login("buyer-a", "buyer-a-demo-pw");

        var me = get("/api/me", cookie);
        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(me.getBody()).containsEntry("username", "buyer-a");
        // 역할 계약 — 프런트 분기가 roles: ["ROLE_*"]에 의존한다
        assertThat((List<String>) me.getBody().get("roles"))
                .containsExactly("ROLE_BUYER");

        var orders = get("/api/orders", cookie);
        assertThat(orders.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<?> body = (List<?>) orders.getBody().get("orders");
        assertThat(body).hasSize(1);
        assertThat(((Map<?, ?>) body.get(0)).get("id").toString())
                .isEqualTo(String.valueOf(buyerAOrder));
        assertThat((List<String>) ((Map<?, ?>) body.get(0)).get("productIds"))
                .containsExactly("prod-score-001", "prod-score-002");
        var detail = get("/api/orders/" + buyerAOrder, cookie);
        assertThat(((List<Map<String, Object>>) detail.getBody().get("items"))
                .stream().map(item -> item.get("productId")).toList())
                .containsExactly("prod-score-001", "prod-score-002");
    }

    @Test
    void buyerCannotReadOtherBuyersOrder_Idor() {
        String cookieA = login("buyer-a", "buyer-a-demo-pw");
        String cookieB = login("buyer-b", "buyer-b-demo-pw");

        // 양방향 IDOR — 타인 주문은 존재 여부를 새지 않게 404로 통일
        assertThat(get("/api/orders/" + buyerBOrder, cookieA).getStatusCode())
                .as("buyer-a → buyer-b 주문").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("/api/orders/" + buyerAOrder, cookieB).getStatusCode())
                .as("buyer-b → buyer-a 주문").isEqualTo(HttpStatus.NOT_FOUND);

        // 자기 주문과 존재하지 않는 주문 구분
        assertThat(get("/api/orders/" + buyerAOrder, cookieA).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(get("/api/orders/999999", cookieA).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void buyerCannotAccessOperatorApi() {
        String cookie = login("buyer-a", "buyer-a-demo-pw");
        assertThat(get("/api/admin/orders", cookie).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void operatorCanAccessOperatorApiButNotBuyerOrders() {
        jdbc.update("INSERT INTO order_item(order_id, product_id) "
                + "VALUES (?, 'prod-score-002')", buyerAOrder);
        String cookie = login("operator", "operator-demo-pw");

        var admin = get("/api/admin/orders", cookie);
        assertThat(admin.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<?> orders = (List<?>) admin.getBody().get("orders");
        var buyerIds = orders.stream()
                .map(o -> ((Map<?, ?>) o).get("buyerId").toString()).toList();
        assertThat(buyerIds).containsExactlyInAnyOrder("buyer-a", "buyer-b");
        var buyerA = orders.stream().map(o -> (Map<?, ?>) o)
                .filter(o -> buyerAOrder == ((Number) o.get("id")).longValue())
                .findFirst().orElseThrow();
        assertThat((List<String>) buyerA.get("productIds"))
                .containsExactly("prod-score-001", "prod-score-002");

        // 운영자는 buyer 전용 경로에 접근 못함(역할 분리)
        assertThat(get("/api/orders", cookie).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("/api/orders/" + buyerAOrder, cookie).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        // me/logout은 인증된 모든 역할에 개방
        assertThat(get("/api/me", cookie).getStatusCode()).isEqualTo(HttpStatus.OK);
        var headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, cookie);
        assertThat(rest().exchange("http://localhost:" + port + "/api/auth/logout",
                HttpMethod.POST, new HttpEntity<>(headers), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    private org.springframework.http.ResponseEntity<Map> postEvent(
            String cookie, Map<String, Object> body) {
        var headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, cookie);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest().exchange("http://localhost:" + port + "/api/admin/events",
                HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    @Test
    void paymentEventsRequireOperatorRole() {
        String buyerCookie = login("buyer-a", "buyer-a-demo-pw");
        assertThat(postEvent(buyerCookie, Map.of(
                "eventId", "evt-x", "type", "payment.approved",
                "orderId", buyerAOrder)).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(postEvent(null, Map.of(
                "eventId", "evt-x", "type", "payment.approved",
                "orderId", buyerAOrder)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void paymentEventLifecycleOverHttp() {
        // pending 주문을 만들고 승인→중복→불법전이까지 HTTP로 검증
        Long pending = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES ('buyer-a', 'pending')"
                        + " RETURNING id", Long.class);
        jdbc.update("INSERT INTO order_item(order_id, product_id) VALUES (?, 'prod-score-001')",
                pending);
        String op = login("operator", "operator-demo-pw");

        var approve = postEvent(op, Map.of("eventId", "evt-http-1",
                "type", "payment.approved", "orderId", pending));
        assertThat(approve.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(approve.getBody()).containsEntry("result", "applied");

        // 동일 eventId 재전송 → 동일 결과(멱등)
        var dup = postEvent(op, Map.of("eventId", "evt-http-1",
                "type", "payment.approved", "orderId", pending));
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dup.getBody()).containsEntry("result", "applied");

        // 역순 이벤트 → 409 + 거부 기록
        var illegal = postEvent(op, Map.of("eventId", "evt-http-2",
                "type", "payment.approved", "orderId", pending));
        assertThat(illegal.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(illegal.getBody()).containsEntry("result", "rejected");
    }

    @Test
    void downloadGateAuthzAndDecision() {
        // 미인증 → 401
        assertThat(get("/api/orders/" + buyerAOrder + "/items/1/download", null)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        String cookieA = login("buyer-a", "buyer-a-demo-pw");
        String cookieB = login("buyer-b", "buyer-b-demo-pw");
        Long itemA = jdbc.queryForObject(
                "SELECT id FROM order_item WHERE order_id = ?", Long.class, buyerAOrder);
        Long itemB = jdbc.queryForObject(
                "SELECT id FROM order_item WHERE order_id = ?", Long.class, buyerBOrder);

        // 타인 주문 항목 → 404(존재 여부 누출 없음)
        assertThat(get("/api/orders/" + buyerBOrder + "/items/" + itemB + "/download",
                cookieA).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // 내 주문인데 남의 항목 → 404
        assertThat(get("/api/orders/" + buyerAOrder + "/items/" + itemB + "/download",
                cookieA).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // paid인데 entitlement 없음 → 403 ENTITLEMENT_MISSING
        var missing = get("/api/orders/" + buyerAOrder + "/items/" + itemA + "/download",
                cookieA);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(missing.getBody()).containsEntry("code", "ENTITLEMENT_MISSING");

        // active entitlement + ready 사본 → 200 PDF 스트림(M2-3)
        jdbc.update("INSERT INTO entitlement(order_item_id, status, max_downloads) "
                + "VALUES (?, 'active', 5)", itemA);
        org.mockito.Mockito.when(copies.getOrCreate(itemA)).thenReturn(
                new com.wishket.scoredemo.copies.CopyService.Copy(
                        1, itemA, "prod-score-001", 1, "copies/x.pdf", "sha",
                        "ready", java.time.OffsetDateTime.now()));
        byte[] pdf = "%PDF-live".getBytes();
        org.mockito.Mockito.when(s3.getObject(org.mockito.ArgumentMatchers.any(
                software.amazon.awssdk.services.s3.model.GetObjectRequest.class)))
                .thenReturn(new software.amazon.awssdk.core.ResponseInputStream<>(
                        software.amazon.awssdk.services.s3.model.GetObjectResponse
                                .builder().contentLength((long) pdf.length).build(),
                        software.amazon.awssdk.http.AbortableInputStream.create(
                                new java.io.ByteArrayInputStream(pdf))));
        var headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, cookieA);
        headers.add(HttpHeaders.RANGE, "bytes=0-3"); // Range 미지원 — 무시되고 전체 반환
        var ok = rest().exchange("http://localhost:" + port
                        + "/api/orders/" + buyerAOrder + "/items/" + itemA + "/download",
                HttpMethod.GET, new HttpEntity<>(headers), byte[].class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getHeaders().getContentType())
                .isEqualTo(MediaType.APPLICATION_PDF);
        assertThat(ok.getHeaders().getCacheControl()).contains("no-store");
        assertThat(ok.getHeaders().getFirst("X-Content-Type-Options"))
                .isEqualTo("nosniff");
        assertThat(ok.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
                .contains("attachment").contains("filename*=UTF-8''")
                .contains(com.wishket.scoredemo.copies.CopyService
                        .traceIdFor(itemA));
        assertThat(ok.getBody()).isEqualTo(pdf);
        // Range 미지원 — 206도, Accept-Ranges 광고도 아닌 전체 200 응답
        assertThat(ok.getHeaders().getFirst(HttpHeaders.ACCEPT_RANGES)).isNull();
        // 카운트 차감 확인
        Integer count = jdbc.queryForObject(
                "SELECT download_count FROM entitlement WHERE order_item_id = ?",
                Integer.class, itemA);
        assertThat(count).isEqualTo(1);
    }

    @Test
    void refundImmediatelyBlocksDownload() {
        // M2-4: 환불 이벤트 다음 다운로드 요청부터 즉시 거부된다
        String cookieA = login("buyer-a", "buyer-a-demo-pw");
        String op = login("operator", "operator-demo-pw");
        Long itemA = jdbc.queryForObject(
                "SELECT id FROM order_item WHERE order_id = ?", Long.class, buyerAOrder);
        jdbc.update("INSERT INTO entitlement(order_item_id, status, max_downloads) "
                + "VALUES (?, 'active', 5)", itemA);
        org.mockito.Mockito.when(copies.getOrCreate(itemA)).thenReturn(
                new com.wishket.scoredemo.copies.CopyService.Copy(
                        1, itemA, "prod-score-001", 1, "copies/x.pdf", "sha",
                        "ready", java.time.OffsetDateTime.now()));
        byte[] pdf = "%PDF-live".getBytes();
        org.mockito.Mockito.when(s3.getObject(org.mockito.ArgumentMatchers.any(
                software.amazon.awssdk.services.s3.model.GetObjectRequest.class)))
                .thenReturn(new software.amazon.awssdk.core.ResponseInputStream<>(
                        software.amazon.awssdk.services.s3.model.GetObjectResponse
                                .builder().contentLength((long) pdf.length).build(),
                        software.amazon.awssdk.http.AbortableInputStream.create(
                                new java.io.ByteArrayInputStream(pdf))));

        // 환불 전 — 다운로드 허용
        var before = rest().exchange("http://localhost:" + port + "/api/orders/"
                        + buyerAOrder + "/items/" + itemA + "/download",
                HttpMethod.GET, new HttpEntity<>(cookieHeader(cookieA)), byte[].class);
        assertThat(before.getStatusCode()).isEqualTo(HttpStatus.OK);

        // 운영자가 환불 이벤트 전송
        var refund = postEvent(op, Map.of("eventId", "evt-refund-dl",
                "type", "payment.cancelled", "orderId", buyerAOrder));
        assertThat(refund.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refund.getBody()).containsEntry("result", "applied")
                .containsEntry("orderStatus", "refunded");

        // 환불 후 — 다음 요청부터 즉시 403, 카운트도 더 차감되지 않는다
        var after = get("/api/orders/" + buyerAOrder + "/items/" + itemA + "/download",
                cookieA);
        assertThat(after.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(after.getBody()).containsEntry("code", "ORDER_NOT_PAID");
        Integer count = jdbc.queryForObject(
                "SELECT download_count FROM entitlement WHERE order_item_id = ?",
                Integer.class, itemA);
        assertThat(count).isEqualTo(1);
        // entitlement도 함께 회수됨 — 주문 상태와 이중으로 차단된다
        assertThat(jdbc.queryForObject(
                "SELECT status FROM entitlement WHERE order_item_id = ?",
                String.class, itemA)).isEqualTo("revoked");
    }

    @Test
    void presignExperimentIsOperatorOnly() {
        // M2-4 선택 실험 엔드포인트 — 운영자만 접근, 구매자·미인증은 거부
        Long itemA = jdbc.queryForObject(
                "SELECT id FROM order_item WHERE order_id = ?", Long.class, buyerAOrder);
        String buyerCookie = login("buyer-a", "buyer-a-demo-pw");
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        var unauth = rest().exchange("http://localhost:" + port
                        + "/api/admin/experiments/presign", HttpMethod.POST,
                new HttpEntity<>(Map.of("orderItemId", itemA, "ttlSeconds", 60),
                        headers), Map.class);
        assertThat(unauth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        headers.add(HttpHeaders.COOKIE, buyerCookie);
        var buyer = rest().exchange("http://localhost:" + port
                        + "/api/admin/experiments/presign", HttpMethod.POST,
                new HttpEntity<>(Map.of("orderItemId", itemA, "ttlSeconds", 60),
                        headers), Map.class);
        assertThat(buyer.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 운영자 — ready 사본 없으면 404
        String op = login("operator", "operator-demo-pw");
        var noCopy = rest().exchange("http://localhost:" + port
                        + "/api/admin/experiments/presign", HttpMethod.POST,
                new HttpEntity<>(Map.of("orderItemId", itemA, "ttlSeconds", 60),
                        cookieHeader(op)), Map.class);
        assertThat(noCopy.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // ready 사본 + active entitlement이면 서명 URL + 만료 시각 반환
        // (발급은 카운트 미소비)
        jdbc.update("INSERT INTO entitlement(order_item_id, status, max_downloads) "
                + "VALUES (?, 'active', 5)", itemA);
        jdbc.update("INSERT INTO watermarked_copy(order_item_id, product_id, "
                + "asset_version, object_key, checksum, status) "
                + "VALUES (?, 'prod-score-001', 1, 'copies/x.pdf', 'sha', 'ready')",
                itemA);
        var issued = rest().exchange("http://localhost:" + port
                        + "/api/admin/experiments/presign", HttpMethod.POST,
                new HttpEntity<>(Map.of("orderItemId", itemA, "ttlSeconds", 60),
                        cookieHeader(op)), Map.class);
        assertThat(issued.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((String) issued.getBody().get("url"))
                .contains("copies/x.pdf").contains("X-Amz-Expires=60");
        assertThat(issued.getBody().get("expiresAt")).isNotNull();
        // URL 발급은 다운로드가 아니다 — 카운트·감사 모두 미소비
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM download_attempt", Integer.class)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT download_count FROM entitlement WHERE order_item_id = ?",
                Integer.class, itemA)).isZero();
    }

    @Test
    void presignRejectsRefundedOrInactiveOrder() {
        // 실험 엔드포인트도 게이트 우회 통로가 되면 안 된다 —
        // 환불된 주문·비활성 entitlement의 사본에는 URL을 발급하지 않는다
        Long itemA = jdbc.queryForObject(
                "SELECT id FROM order_item WHERE order_id = ?", Long.class, buyerAOrder);
        jdbc.update("INSERT INTO entitlement(order_item_id, status, max_downloads) "
                + "VALUES (?, 'revoked', 5)", itemA);
        jdbc.update("INSERT INTO watermarked_copy(order_item_id, product_id, "
                + "asset_version, object_key, checksum, status) "
                + "VALUES (?, 'prod-score-001', 1, 'copies/x.pdf', 'sha', 'ready')",
                itemA);
        String op = login("operator", "operator-demo-pw");

        // entitlement revoked → 403
        var revoked = rest().exchange("http://localhost:" + port
                        + "/api/admin/experiments/presign", HttpMethod.POST,
                new HttpEntity<>(Map.of("orderItemId", itemA, "ttlSeconds", 60),
                        cookieHeader(op)), Map.class);
        assertThat(revoked.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(revoked.getBody()).containsEntry("code", "ENTITLEMENT_INACTIVE");

        // 주문 refunded → 403
        jdbc.update("UPDATE orders SET status='refunded' WHERE id=?", buyerAOrder);
        var refunded = rest().exchange("http://localhost:" + port
                        + "/api/admin/experiments/presign", HttpMethod.POST,
                new HttpEntity<>(Map.of("orderItemId", itemA, "ttlSeconds", 60),
                        cookieHeader(op)), Map.class);
        assertThat(refunded.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    private HttpHeaders cookieHeader(String cookie) {
        var h = new HttpHeaders();
        h.add(HttpHeaders.COOKIE, cookie);
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    // ---- M2-5: 최소 시연 화면용 API + 정적 페이지 ----

    @Test
    void buyerOrderDetailShowsEntitlementWithoutObjectKeys() {
        String cookieA = login("buyer-a", "buyer-a-demo-pw");
        Long itemA = jdbc.queryForObject(
                "SELECT id FROM order_item WHERE order_id = ?", Long.class, buyerAOrder);
        jdbc.update("INSERT INTO entitlement(order_item_id, status, expires_at, "
                + "max_downloads, download_count) VALUES (?, 'active', "
                + "now() + interval '7 days', 5, 2)", itemA);
        jdbc.update("INSERT INTO watermarked_copy(order_item_id, product_id, "
                + "asset_version, object_key, checksum, status) "
                + "VALUES (?, 'prod-score-001', 1, 'secret-key.pdf', 'sha', 'ready')",
                itemA);

        var res = get("/api/orders/" + buyerAOrder, cookieA);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<?> items = (List<?>) res.getBody().get("items");
        Map<?, ?> item = (Map<?, ?>) items.get(0);
        Map<?, ?> ent = (Map<?, ?>) item.get("entitlement");
        assertThat(ent.get("status")).isEqualTo("active");
        assertThat(((Number) ent.get("maxDownloads")).intValue()).isEqualTo(5);
        assertThat(((Number) ent.get("downloadCount")).intValue()).isEqualTo(2);
        assertThat(((Number) ent.get("remainingDownloads")).intValue()).isEqualTo(3);
        assertThat(ent.get("expiresAt")).isNotNull();
        assertThat(item.get("copyStatus")).isEqualTo("ready");
        // 원본·사본 객체 키는 응답에 노출되지 않는다
        assertThat(res.getBody().toString()).doesNotContain("secret-key")
                .doesNotContain("object_key").doesNotContain("originals/");
        // 응답 확장 후에도 타인 주문 상세는 404로 통일된다
        assertThat(get("/api/orders/" + buyerBOrder, cookieA).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void adminOrderDetailShowsAttemptsAndCopies() {
        String op = login("operator", "operator-demo-pw");
        String cookieA = login("buyer-a", "buyer-a-demo-pw");
        Long itemA = jdbc.queryForObject(
                "SELECT id FROM order_item WHERE order_id = ?", Long.class, buyerAOrder);
        Long ent = jdbc.queryForObject(
                "INSERT INTO entitlement(order_item_id, status, max_downloads) "
                        + "VALUES (?, 'revoked', 5) RETURNING id", Long.class, itemA);
        jdbc.update("INSERT INTO watermarked_copy(order_item_id, product_id, "
                + "asset_version, object_key, checksum, status) "
                + "VALUES (?, 'prod-score-001', 1, 'copies/x.pdf', 'sha', 'ready')",
                itemA);
        jdbc.update("INSERT INTO download_attempt(entitlement_id, decision, reason) "
                + "VALUES (?, 'denied', 'ENTITLEMENT_REVOKED')", ent);
        jdbc.update("INSERT INTO download_attempt(entitlement_id, decision, reason) "
                + "VALUES (?, 'allowed', NULL)", ent);

        var res = get("/api/admin/orders/" + buyerAOrder, op);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).containsEntry("buyerId", "buyer-a")
                .containsEntry("status", "paid");
        List<?> items = (List<?>) res.getBody().get("items");
        Map<?, ?> item = (Map<?, ?>) items.get(0);
        Map<?, ?> entView = (Map<?, ?>) item.get("entitlement");
        assertThat(entView.get("status")).isEqualTo("revoked");
        Map<?, ?> copy = (Map<?, ?>) item.get("copy");
        assertThat(copy.get("status")).isEqualTo("ready");
        List<?> attempts = (List<?>) item.get("attempts");
        assertThat(attempts).hasSize(2);
        Map<?, ?> denied = (Map<?, ?>) attempts.get(0);
        assertThat(denied.get("decision")).isEqualTo("denied");
        assertThat(denied.get("reason")).isEqualTo("ENTITLEMENT_REVOKED");
        assertThat(denied.get("attemptedAt")).isNotNull();
        // 운영자 조회에도 객체 키는 노출하지 않는다
        assertThat(res.getBody().toString()).doesNotContain("copies/x.pdf");

        // 구매자·미인증·없는 주문 차단
        assertThat(get("/api/admin/orders/" + buyerAOrder, cookieA).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("/api/admin/orders/" + buyerAOrder, null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/admin/orders/999999", op).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---- M3-1: 수동 재처리 경로 + 생성 실패 이력 ----

    @Test
    void adminReprocessEndpointIsOperatorOnlyAndSurfacesResult() {
        Long itemA = jdbc.queryForObject(
                "SELECT id FROM order_item WHERE order_id = ?", Long.class, buyerAOrder);
        String op = login("operator", "operator-demo-pw");
        String cookieA = login("buyer-a", "buyer-a-demo-pw");

        // 미인증 → 401, 구매자 → 403
        assertThat(rest().exchange("http://localhost:" + port
                        + "/api/admin/copies/" + itemA + "/reprocess",
                HttpMethod.POST, new HttpEntity<>(new HttpHeaders()), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(rest().exchange("http://localhost:" + port
                        + "/api/admin/copies/" + itemA + "/reprocess",
                HttpMethod.POST, new HttpEntity<>(cookieHeader(cookieA)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 없는 항목 → 404
        org.mockito.Mockito.when(copies.regenerate(999999L)).thenThrow(
                new java.util.NoSuchElementException("order_item 없음: 999999"));
        assertThat(rest().exchange("http://localhost:" + port
                        + "/api/admin/copies/999999/reprocess",
                HttpMethod.POST, new HttpEntity<>(cookieHeader(op)), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // 이번 호출 이전의 실패 기록은 응답에 섞이지 않는다
        jdbc.update("INSERT INTO copy_attempt(order_item_id, stage, code, "
                + "retryable) VALUES (?, 'fetch', 'ORIGINAL_MISSING', false)",
                itemA);
        // 생성 실패 → 500 + GENERATION_FAILED + 이번 호출의 최근 실패 분류
        org.mockito.Mockito.when(copies.regenerate(itemA)).thenAnswer(inv -> {
            // 실제 서비스가 하듯 이번 호출 안에서 copy_attempt를 남기고 실패
            jdbc.update("INSERT INTO copy_attempt(order_item_id, stage, code, "
                    + "retryable, created_at) VALUES (?, 'upload', 'S3_ERROR', "
                    + "true, ?)", itemA, java.sql.Timestamp.from(
                    java.time.Instant.now().plusSeconds(1)));
            throw new IllegalStateException("사본 생성 대기 시간 초과");
        });
        var failed = rest().exchange("http://localhost:" + port
                        + "/api/admin/copies/" + itemA + "/reprocess",
                HttpMethod.POST, new HttpEntity<>(cookieHeader(op)), Map.class);
        assertThat(failed.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(failed.getBody()).containsEntry("code", "GENERATION_FAILED")
                .containsEntry("lastStage", "upload")
                .containsEntry("lastCode", "S3_ERROR")
                .containsEntry("retryable", true);

        // 성공 → 200 + ready (thenThrow 이후 재스텁은 doReturn으로)
        org.mockito.Mockito.doReturn(
                new com.wishket.scoredemo.copies.CopyService.Copy(
                        9, itemA, "prod-score-001", 1, "copies/x.pdf", "sha",
                        "ready", java.time.OffsetDateTime.now()))
                .when(copies).regenerate(itemA);
        var ok = rest().exchange("http://localhost:" + port
                        + "/api/admin/copies/" + itemA + "/reprocess",
                HttpMethod.POST, new HttpEntity<>(cookieHeader(op)), Map.class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("status", "ready")
                .containsEntry("orderItemId", itemA.intValue());
        // 재처리 응답에도 객체 키는 포함하지 않는다
        assertThat(ok.getBody().toString()).doesNotContain("copies/x.pdf");
    }

    @Test
    void streamInterruptionIsAuditedAsFailedAttempt() {
        // M3-1: 응답 시작(카운트 차감) 후 전송이 끊기면 'failed' 감사가 남는다
        String cookieA = login("buyer-a", "buyer-a-demo-pw");
        Long itemA = jdbc.queryForObject(
                "SELECT id FROM order_item WHERE order_id = ?", Long.class, buyerAOrder);
        Long ent = jdbc.queryForObject(
                "INSERT INTO entitlement(order_item_id, status, max_downloads) "
                        + "VALUES (?, 'active', 5) RETURNING id", Long.class, itemA);
        org.mockito.Mockito.when(copies.getOrCreate(itemA)).thenReturn(
                new com.wishket.scoredemo.copies.CopyService.Copy(
                        1, itemA, "prod-score-001", 1, "copies/x.pdf", "sha",
                        "ready", java.time.OffsetDateTime.now()));
        // 전송 도중 IOException을 던지는 스트림 — 스토리지/연결 중단을 모사
        var failing = new java.io.InputStream() {
            @Override
            public int read() throws java.io.IOException {
                throw new java.io.IOException("simulated stream abort");
            }

            @Override
            public int read(byte[] b, int off, int len) throws java.io.IOException {
                throw new java.io.IOException("simulated stream abort");
            }
        };
        org.mockito.Mockito.when(s3.getObject(org.mockito.ArgumentMatchers.any(
                software.amazon.awssdk.services.s3.model.GetObjectRequest.class)))
                .thenReturn(new software.amazon.awssdk.core.ResponseInputStream<>(
                        software.amazon.awssdk.services.s3.model.GetObjectResponse
                                .builder().contentLength(100L).build(),
                        software.amazon.awssdk.http.AbortableInputStream
                                .create(failing)));
        try {
            rest().exchange("http://localhost:" + port + "/api/orders/"
                            + buyerAOrder + "/items/" + itemA + "/download",
                    HttpMethod.GET, new HttpEntity<>(cookieHeader(cookieA)),
                    byte[].class);
        } catch (org.springframework.web.client.ResourceAccessException ignored) {
            // 200 헤더 후 본문이 끊기면 클라이언트는 오류를 본다 — 서버 감사가 목적
        }

        var rows = jdbc.queryForList(
                "SELECT decision, reason, retryable FROM download_attempt "
                        + "WHERE entitlement_id = ? ORDER BY id", ent);
        // 카운트 차감 = 응답 시작: 'allowed'와 'failed/STREAM_INTERRUPTED'가 함께 남는다
        assertThat(rows).extracting(r -> r.get("decision"))
                .containsExactly("allowed", "failed");
        assertThat(rows.get(1).get("reason")).isEqualTo("STREAM_INTERRUPTED");
        assertThat(rows.get(1).get("retryable")).isEqualTo(true);
        // 카운트는 되돌리지 않는다
        assertThat(jdbc.queryForObject(
                "SELECT download_count FROM entitlement WHERE id = ?",
                Integer.class, ent)).isEqualTo(1);
    }

    @Test
    void adminDetailShowsCopyAttemptFailures() {
        String op = login("operator", "operator-demo-pw");
        Long itemA = jdbc.queryForObject(
                "SELECT id FROM order_item WHERE order_id = ?", Long.class, buyerAOrder);
        jdbc.update("INSERT INTO copy_attempt(order_item_id, stage, code, "
                + "retryable, detail) VALUES (?, 'upload', 'S3_ERROR', true, "
                + "'minio 503')", itemA);

        var res = get("/api/admin/orders/" + buyerAOrder, op);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<?> items = (List<?>) res.getBody().get("items");
        Map<?, ?> item = (Map<?, ?>) items.get(0);
        List<?> copyAttempts = (List<?>) item.get("copyAttempts");
        assertThat(copyAttempts).hasSize(1);
        Map<?, ?> att = (Map<?, ?>) copyAttempts.get(0);
        assertThat(att.get("stage")).isEqualTo("upload");
        assertThat(att.get("code")).isEqualTo("S3_ERROR");
        assertThat(att.get("retryable")).isEqualTo(true);
        assertThat(att.get("createdAt")).isNotNull();
    }

    @Test
    void demoPageIsServedWithoutAuthAndContainsNoObjectKeys() {
        var res = rest().getForEntity("http://localhost:" + port + "/",
                String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).contains("DEMO").contains("합성");
        assertThat(res.getBody()).doesNotContain("score-demo-copies")
                .doesNotContain("originals/");

        // 정적 셸의 JS/CSS도 비인증으로 서빙된다(데이터는 /api/** 인가로 보호)
        assertThat(rest().getForEntity("http://localhost:" + port + "/app.js",
                String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rest().getForEntity("http://localhost:" + port + "/style.css",
                String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rest().getForEntity("http://localhost:" + port + "/logo.svg",
                String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rest().getForEntity("http://localhost:" + port + "/favicon.svg",
                String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        // 허용 목록 밖 경로는 여전히 인증이 필요하다
        assertThat(rest().getForEntity("http://localhost:" + port + "/secret.txt",
                String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void logoutInvalidatesSession() {
        String cookie = login("buyer-a", "buyer-a-demo-pw");
        var headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, cookie);
        var res = rest().exchange("http://localhost:" + port + "/api/auth/logout",
                HttpMethod.POST, new HttpEntity<>(headers), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/api/orders", cookie).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
