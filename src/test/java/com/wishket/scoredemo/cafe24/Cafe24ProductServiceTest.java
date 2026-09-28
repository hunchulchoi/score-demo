package com.wishket.scoredemo.cafe24;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * M4-2: 합성 상품의 카페24 Admin API 등록·갱신·조회·정리.
 * 외부키는 custom_product_code에 실리고, product_no는 cafe24_product_map에
 * 매핑된다. upstream은 MockRestServiceServer, DB는 실 Postgres로 검증한다.
 */
@Testcontainers(disabledWithoutDocker = true)
class Cafe24ProductServiceTest {

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate jdbc;

    static final Cafe24Properties PROPS = new Cafe24Properties(
            "testmall", "cid", "csec",
            "https://app.example/oauth/cafe24/callback",
            "mall.read_product,mall.write_product,mall.read_order",
            "2025-03-01", "test-token-key", "");

    static final String BASE =
            "https://testmall.cafe24api.com/api/v2/admin/products";

    RestClient.Builder http = RestClient.builder();
    MockRestServiceServer server;
    Cafe24OAuthService oauth;
    Cafe24ProductService service;
    List<Long> sleeps = new ArrayList<>();

    static final Cafe24ProductService.ProductFeed ITEM = feed(
            "prod-score-001", 1, "12000.00");

    @BeforeAll
    static void migrate() {
        var ds = new DriverManagerDataSource(
                pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        jdbc = new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).load().migrate();
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM cafe24_product_map");
        jdbc.update("DELETE FROM cafe24_token");
        jdbc.update("DELETE FROM oauth_state");
        seedAsset("prod-score-001", 1);
        seedAsset("prod-score-002", 1);
        seedToken("AT-1", "RT-1");
        server = MockRestServiceServer.bindTo(http).build();
        oauth = new Cafe24OAuthService(jdbc, PROPS, http,
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        sleeps.clear();
        service = new Cafe24ProductService(jdbc, PROPS, http, oauth,
                sleeps::add);
    }

    static Cafe24ProductService.ProductFeed feed(String productId, int version,
                                                 String price) {
        String key = Cafe24ProductService.externalKey(productId);
        return new Cafe24ProductService.ProductFeed(key, productId, version,
                "[DEMO] 합성 악보 " + productId,
                "DEMO 합성 상품 — 실제 출판사 상품 아님 (asset v" + version + ")",
                price);
    }

    // ---------- 생성 ----------

    @Test
    void createsProductWhenNothingExists() {
        server.expect(requestTo(BASE + "?custom_product_code=DEMO-PROD-SCORE-001"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer AT-1"))
                .andExpect(header("X-Cafe24-Api-Version", "2025-03-01"))
                .andRespond(withSuccess("{\"products\":[]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(Matchers.allOf(
                        Matchers.containsString("\"request\""),
                        Matchers.containsString(
                                "\"custom_product_code\":\"DEMO-PROD-SCORE-001\""),
                        Matchers.containsString("\"product_name\""),
                        Matchers.containsString("\"description\""),
                        Matchers.containsString("\"price\":\"12000.00\""),
                        Matchers.containsString("\"shop_no\":1"))))
                .andRespond(withStatus(HttpStatus.CREATED).body(
                        "{\"product\":{\"product_no\":1001}}").contentType(MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(ITEM));

        assertThat(res.get("created")).isEqualTo(1);
        assertThat(res.get("failed")).isEqualTo(List.of());
        var row = jdbc.queryForMap(
                "SELECT * FROM cafe24_product_map WHERE external_key = ?",
                "DEMO-PROD-SCORE-001");
        assertThat(((Number) row.get("product_no")).longValue()).isEqualTo(1001L);
        assertThat(row.get("product_id")).isEqualTo("prod-score-001");
        assertThat(row.get("asset_version")).isEqualTo(1);
        assertThat(row.get("status")).isEqualTo("registered");
        server.verify();
    }

    // ---------- 멱등 upsert ----------

    @Test
    void resyncWithUnchangedProductDoesNotWrite() {
        // 기대 호출을 전부 선언하고 sync를 두 번 돌린다 — MockRestServiceServer는
        // 요청이 시작된 뒤엔 expect를 추가할 수 없다. 2차에서 PUT/POST가 나가면
        // server.verify()가 "no further requests expected"로 잡는다.
        expectSearchEmpty("DEMO-PROD-SCORE-001");
        server.expect(requestTo(BASE)).andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CREATED).body(
                        "{\"product\":{\"product_no\":1001}}").contentType(MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(productEnvelope(1001,
                        "[DEMO] 합성 악보 prod-score-001",
                        "DEMO 합성 상품 — 실제 출판사 상품 아님 (asset v1)",
                        "12000.00", "T"),
                        MediaType.APPLICATION_JSON));

        service.sync(List.of(ITEM));
        var res = service.sync(List.of(ITEM));

        assertThat(res.get("created")).isEqualTo(0);
        assertThat(res.get("updated")).isEqualTo(0);
        assertThat(res.get("unchanged")).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT status FROM cafe24_product_map WHERE external_key = ?",
                String.class, "DEMO-PROD-SCORE-001")).isEqualTo("unchanged");
        server.verify(); // POST 1회 + GET 1회만
    }

    @Test
    void changedPriceOrDescriptionTriggersUpdate() {
        seedMap("DEMO-PROD-SCORE-001", "prod-score-001", 1, 1001L);
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(productEnvelope(1001,
                        "[DEMO] 합성 악보 prod-score-001",
                        "DEMO 합성 상품 — 실제 출판사 상품 아님 (asset v1)",
                        "12000.00", "T"),
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(content().string(Matchers.allOf(
                        Matchers.containsString("\"price\":\"15000.00\""),
                        Matchers.containsString("\"request\""))))
                .andRespond(withSuccess(
                        "{\"product\":{\"product_no\":1001}}",
                        MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(feed("prod-score-001", 1, "15000.00")));

        assertThat(res.get("updated")).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT status FROM cafe24_product_map WHERE external_key = ?",
                String.class, "DEMO-PROD-SCORE-001")).isEqualTo("updated");
    }

    @Test
    void adoptsExistingUpstreamProductByCustomCode() {
        // 로컬 매핑은 없지만 upstream에 같은 custom_product_code가 있으면
        // 새로 만들지 않고 그 product_no를 채택한다(중복 방지의 두 번째 관문)
        server.expect(requestTo(BASE + "?custom_product_code=DEMO-PROD-SCORE-001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"products\":[" + productJson(2002,
                        "[DEMO] 합성 악보 prod-score-001",
                        "DEMO 합성 상품 — 실제 출판사 상품 아님 (asset v1)",
                        "12000.00", "T") + "]}",
                        MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(ITEM));

        assertThat(res.get("created")).isEqualTo(0);
        assertThat(((Number) jdbc.queryForObject(
                "SELECT product_no FROM cafe24_product_map WHERE external_key = ?",
                Long.class, "DEMO-PROD-SCORE-001")).longValue()).isEqualTo(2002L);
        server.verify(); // POST 호출 없음
    }

    @Test
    void recreatesWhenMappedProductDisappeared() {
        seedMap("DEMO-PROD-SCORE-001", "prod-score-001", 1, 1001L);
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));
        // 매핑된 상품이 사라졌으면 custom code로 재검색 후 없으면 재생성
        expectSearchEmpty("DEMO-PROD-SCORE-001");
        server.expect(requestTo(BASE))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CREATED).body(
                        "{\"product\":{\"product_no\":3003}}").contentType(MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(ITEM));

        assertThat(res.get("created")).isEqualTo(1);
        assertThat(((Number) jdbc.queryForObject(
                "SELECT product_no FROM cafe24_product_map WHERE external_key = ?",
                Long.class, "DEMO-PROD-SCORE-001")).longValue()).isEqualTo(3003L);
    }

    // ---------- 호출 제한 / 401 ----------

    @Test
    void retriesOn429ThenSucceeds() {
        server.expect(requestTo(BASE + "?custom_product_code=DEMO-PROD-SCORE-001"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                        .headers(new org.springframework.http.HttpHeaders() {{
                            add("Retry-After", "0");
                        }}));
        server.expect(requestTo(BASE + "?custom_product_code=DEMO-PROD-SCORE-001"))
                .andRespond(withSuccess("{\"products\":[]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CREATED).body(
                        "{\"product\":{\"product_no\":1001}}").contentType(MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(ITEM));

        assertThat(res.get("created")).isEqualTo(1);
        assertThat(sleeps).isNotEmpty(); // 백오프가 실제로 호출됨
        server.verify();
    }

    @Test
    void persistent429MarksItemFailedAndContinues() {
        for (int i = 0; i < 3; i++) {
            server.expect(requestTo(BASE
                    + "?custom_product_code=DEMO-PROD-SCORE-001"))
                    .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        }
        // 두 번째 항목은 정상 처리되어야 한다
        server.expect(requestTo(BASE
                + "?custom_product_code=DEMO-PROD-SCORE-002"))
                .andRespond(withSuccess("{\"products\":[]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CREATED).body(
                        "{\"product\":{\"product_no\":1002}}").contentType(MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(ITEM, feed("prod-score-002", 1, "9000.00")));

        assertThat(res.get("created")).isEqualTo(1);
        var failed = (List<?>) res.get("failed");
        assertThat(failed).hasSize(1);
        assertThat(String.valueOf(failed.get(0)))
                .contains("DEMO-PROD-SCORE-001", "RATE_LIMITED");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM cafe24_product_map WHERE external_key = ?",
                String.class, "DEMO-PROD-SCORE-001")).isEqualTo("failed");
        assertThat(jdbc.queryForObject(
                "SELECT last_error FROM cafe24_product_map WHERE external_key = ?",
                String.class, "DEMO-PROD-SCORE-001"))
                .isEqualTo("RATE_LIMITED");
    }

    @Test
    void refreshesTokenOnceOn401() {
        seedMap("DEMO-PROD-SCORE-001", "prod-score-001", 1, 1001L);
        // 첫 GET 401 → 토큰 갱신 → 재시도 성공
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(header("Authorization", "Bearer AT-1"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andRespond(withSuccess(
                        "{\"access_token\":\"AT-2\",\"refresh_token\":\"RT-2\","
                                + "\"expires_at\":\"2026-01-01T02:00:00.000+00:00\","
                                + "\"refresh_token_expires_at\":\"2026-01-15T00:00:00.000+00:00\"}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(header("Authorization", "Bearer AT-2"))
                .andRespond(withSuccess(productEnvelope(1001,
                        "[DEMO] 합성 악보 prod-score-001",
                        "DEMO 합성 상품 — 실제 출판사 상품 아님 (asset v1)",
                        "12000.00", "T"),
                        MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(ITEM));
        assertThat(res.get("unchanged")).isEqualTo(1);
        server.verify();
    }

    // ---------- 정리 ----------

    @Test
    void cleanupDeletesMappedProducts() {
        seedMap("DEMO-PROD-SCORE-001", "prod-score-001", 1, 1001L);
        seedMap("DEMO-PROD-SCORE-002", "prod-score-002", 1, 1002L);
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess("{\"product\":{\"product_no\":1001}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/1002"))
                .andExpect(method(HttpMethod.DELETE))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        var res = service.cleanup();

        assertThat(res.get("deleted")).isEqualTo(2);
        assertThat(jdbc.queryForList(
                "SELECT external_key FROM cafe24_product_map"
                        + " WHERE status = 'deleted'")).hasSize(2);
        server.verify();
    }

    @Test
    void cleanupFallsBackToHidingWhenDeleteFails() {
        seedMap("DEMO-PROD-SCORE-001", "prod-score-001", 1, 1001L);
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(method(HttpMethod.DELETE))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST));
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(content().string(Matchers.allOf(
                        Matchers.containsString("\"display\":\"F\""),
                        Matchers.containsString("\"selling\":\"F\""))))
                .andRespond(withSuccess("{\"product\":{\"product_no\":1001}}",
                        MediaType.APPLICATION_JSON));

        var res = service.cleanup();

        assertThat(res.get("hidden")).isEqualTo(1);
        // 비노출 폴백은 deleted가 아니라 hidden으로 기록된다
        assertThat(jdbc.queryForObject(
                "SELECT status FROM cafe24_product_map WHERE external_key = ?",
                String.class, "DEMO-PROD-SCORE-001")).isEqualTo("hidden");
    }

    @Test
    void cleanupFailureIsRecordedNotThrown() {
        seedMap("DEMO-PROD-SCORE-001", "prod-score-001", 1, 1001L);
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(method(HttpMethod.DELETE))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(method(HttpMethod.PUT))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        var res = service.cleanup();

        var failed = (List<?>) res.get("failed");
        assertThat(failed).hasSize(1);
        assertThat(jdbc.queryForObject(
                "SELECT status FROM cafe24_product_map WHERE external_key = ?",
                String.class, "DEMO-PROD-SCORE-001")).isEqualTo("failed");
    }

    // ---------- 외부키/매핑 ----------

    @Test
    void externalKeyFitsCafe24CustomCodeLimit() {
        var key = Cafe24ProductService.externalKey("prod-score-001");
        assertThat(key).isEqualTo("DEMO-PROD-SCORE-001");
        assertThat(key.length()).isLessThanOrEqualTo(40);
    }

    @Test
    void tombstonedProductIsSkippedNotResurrected() {
        // cleanup으로 정리된 상품은 sync가 자동 부활시키지 않는다
        seedMap("DEMO-PROD-SCORE-001", "prod-score-001", 1, 1001L);
        jdbc.update("UPDATE cafe24_product_map SET status = 'hidden'"
                + " WHERE external_key = 'DEMO-PROD-SCORE-001'");

        var res = service.sync(List.of(ITEM));

        assertThat(res.get("skipped")).isEqualTo(1);
        server.verify(); // upstream 호출 0건
    }

    @Test
    void partialMatchSearchResultsAreFilteredOut() {
        // custom_product_code 검색은 부분일치 — 비슷한 코드의 다른 상품을
        // 채택하면 안 된다
        server.expect(requestTo(BASE + "?custom_product_code=DEMO-PROD-SCORE-001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"products\":[" + productJson(9999,
                        "DEMO-PROD-SCORE-001-OLD", "다른 상품", "d",
                        "5000.00", "T") + "]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CREATED).body(
                        "{\"product\":{\"product_no\":4004}}").contentType(MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(ITEM));

        assertThat(res.get("created")).isEqualTo(1);
        assertThat(((Number) jdbc.queryForObject(
                "SELECT product_no FROM cafe24_product_map WHERE external_key = ?",
                Long.class, "DEMO-PROD-SCORE-001")).longValue())
                .isEqualTo(4004L); // 부분일치 상품 9999가 아니라 새 상품
    }

    @Test
    void multipleExactMatchesAreConflict() {
        server.expect(requestTo(BASE + "?custom_product_code=DEMO-PROD-SCORE-001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"products\":["
                        + productJson(1, "DEMO-PROD-SCORE-001", "a", "d",
                                "1.00", "T") + ","
                        + productJson(2, "DEMO-PROD-SCORE-001", "b", "d",
                                "1.00", "T") + "]}",
                        MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(ITEM));

        var failed = (List<?>) res.get("failed");
        assertThat(String.valueOf(failed.get(0))).contains("MAP_CONFLICT");
        server.verify(); // POST 없음
    }

    @Test
    void concurrentSyncDoesNotDuplicateUpstream() throws Exception {
        // POST 응답을 늦춰 두 스레드가 실제로 겹치게 한다 — 첫 스레드가
        // advisory lock을 쥐는 동안 두 번째는 SYNC_IN_PROGRESS로 실패
        var latch = new java.util.concurrent.CountDownLatch(1);
        expectSearchEmpty("DEMO-PROD-SCORE-001");
        server.expect(requestTo(BASE)).andExpect(method(HttpMethod.POST))
                .andRespond(req -> {
                    try {
                        latch.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    var r = new org.springframework.mock.http.client
                            .MockClientHttpResponse(
                                    "{\"product\":{\"product_no\":1001}}"
                                            .getBytes(),
                                    HttpStatus.CREATED);
                    r.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    return r;
                });

        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var results = new java.util.concurrent.CopyOnWriteArrayList<Object>();
        var start = new java.util.concurrent.CountDownLatch(1);
        for (int i = 0; i < 2; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    results.add(service.sync(List.of(ITEM)));
                } catch (Exception e) {
                    results.add(e);
                } finally {
                    latch.countDown();
                }
            });
        }
        start.countDown();
        pool.shutdown();
        pool.awaitTermination(15, java.util.concurrent.TimeUnit.SECONDS);

        assertThat(results).hasSize(2).allSatisfy(r -> assertThat(r)
                .isInstanceOf(Map.class));
        int created = 0, inProgress = 0;
        for (var r : results) {
            var m = (Map<String, Object>) r;
            created += ((Number) m.get("created")).intValue();
            if (!((List<?>) m.get("failed")).isEmpty()) {
                inProgress++;
                assertThat(String.valueOf(m.get("failed")))
                        .contains("SYNC_IN_PROGRESS");
            }
        }
        assertThat(created).isEqualTo(1);   // upstream POST는 정확히 1회
        assertThat(inProgress).isEqualTo(1); // 나머지는 락에 걸림
        server.verify();
    }

    @Test
    void createResponseWithoutProductNoIsFailureNotDuplicate() {
        // 201인데 product_no가 없으면 저장하지 않는다 — 다음 sync의 재POST로
        // upstream 중복이 생기는 것을 막기 위함
        expectSearchEmpty("DEMO-PROD-SCORE-001");
        server.expect(requestTo(BASE)).andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CREATED).body(
                        "{\"product\":{}}").contentType(MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(ITEM));

        var failed = (List<?>) res.get("failed");
        assertThat(String.valueOf(failed.get(0)))
                .contains("UPSTREAM_MALFORMED");
        assertThat(jdbc.queryForObject(
                "SELECT product_no FROM cafe24_product_map"
                        + " WHERE external_key = ?",
                Long.class, "DEMO-PROD-SCORE-001")).isNull();
    }

    @Test
    void numericPriceDoesNotTriggerSpuriousUpdate() {
        // upstream이 price를 숫자 12000으로 주는 경우 — 문자열 "12000.00"과
        // 값이 같으면 PUT하지 않는다
        seedMap("DEMO-PROD-SCORE-001", "prod-score-001", 1, 1001L);
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(
                        "{\"product\":{\"product_no\":1001,"
                                + "\"product_name\":\"[DEMO] 합성 악보 prod-score-001\","
                                + "\"description\":\"DEMO 합성 상품 — 실제 출판사 상품 아님 (asset v1)\","
                                + "\"price\":12000,\"display\":\"T\"}}",
                        MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(ITEM));

        assertThat(res.get("unchanged")).isEqualTo(1);
        server.verify(); // PUT 없음
    }

    @Test
    void upstreamErrorCodeIsRecordedInLastError() {
        seedMap("DEMO-PROD-SCORE-001", "prod-score-001", 1, 1001L);
        server.expect(requestTo(BASE + "/1001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).body(
                        "{\"error\":{\"code\":\"INVALID_FIELD\","
                                + "\"message\":\"x\"}}").contentType(
                        MediaType.APPLICATION_JSON));

        var res = service.sync(List.of(ITEM));

        var failed = (List<?>) res.get("failed");
        assertThat(String.valueOf(failed.get(0)))
                .contains("UPSTREAM_400_INVALID_FIELD");
        assertThat(jdbc.queryForObject(
                "SELECT last_error FROM cafe24_product_map WHERE external_key = ?",
                String.class, "DEMO-PROD-SCORE-001"))
                .isEqualTo("UPSTREAM_400_INVALID_FIELD");
    }

    @Test
    void mappingsExposeProductNoAndVersionWithoutSecrets() {
        seedMap("DEMO-PROD-SCORE-001", "prod-score-001", 1, 1001L);
        var list = service.mappings();
        assertThat(list).hasSize(1);
        var m = list.get(0);
        assertThat(m.get("externalKey")).isEqualTo("DEMO-PROD-SCORE-001");
        assertThat(m.get("productNo")).isEqualTo(1001L);
        assertThat(m.get("assetVersion")).isEqualTo(1);
        assertThat(m.toString()).doesNotContain("AT-1", "csec");
    }

    // ---------- helpers ----------

    private void expectSearchEmpty(String externalKey) {
        server.expect(requestTo(BASE + "?custom_product_code=" + externalKey))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"products\":[]}",
                        MediaType.APPLICATION_JSON));
    }

    private static String productJson(long no, String name, String desc,
                                      String price, String display) {
        return productJson(no, "DEMO-PROD-SCORE-001", name, desc, price,
                display);
    }

    private static String productJson(long no, String code, String name,
                                      String desc, String price,
                                      String display) {
        return "{\"product_no\":" + no + ",\"custom_product_code\":\"" + code
                + "\",\"product_name\":\"" + name
                + "\",\"description\":\"" + desc + "\",\"price\":\"" + price
                + "\",\"display\":\"" + display + "\"}";
    }

    private static String productEnvelope(long no, String name, String desc,
                                          String price, String display) {
        return "{\"product\":" + productJson(no, name, desc, price, display)
                + "}";
    }

    private void seedAsset(String productId, int version) {
        if (jdbc.queryForObject(
                "SELECT count(*) FROM asset WHERE product_id = ? AND version = ?",
                Integer.class, productId, version) == 0) {
            jdbc.update("INSERT INTO asset(product_id, original_key, version,"
                            + " checksum) VALUES (?, ?, ?, ?)",
                    productId, "originals/" + productId + ".pdf", version,
                    "0".repeat(64));
        }
    }

    private void seedMap(String key, String productId, int version, long no) {
        seedAsset(productId, version);
        jdbc.update("INSERT INTO cafe24_product_map(external_key, product_id,"
                        + " asset_version, product_no, status) "
                        + "VALUES (?, ?, ?, ?, 'registered')",
                key, productId, version, no);
    }

    private void seedToken(String at, String rt) {
        jdbc.update("INSERT INTO cafe24_token(mall_id, access_token,"
                        + " refresh_token, expires_at, refresh_token_expires_at)"
                        + " VALUES (?, ?, ?, ?, ?)",
                "testmall", at, rt,
                java.sql.Timestamp.from(Instant.parse("2026-01-01T01:00:00Z")),
                java.sql.Timestamp.from(Instant.parse("2026-01-14T00:00:00Z")));
    }
}
