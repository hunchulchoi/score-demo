package com.wishket.scoredemo.cafe24;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;

import org.flywaydb.core.Flyway;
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
 * M4-1: 카페24 OAuth 인가 URL 생성, state 검증, 코드→토큰 교환,
 * 갱신·회전, 만료/401 시 재인증 신호를 검증한다. 외부 HTTP는
 * MockRestServiceServer로 고정하고 토큰 저장은 실 Postgres로 검증한다.
 */
@Testcontainers(disabledWithoutDocker = true)
class Cafe24OAuthServiceTest {

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate jdbc;

    static final Cafe24Properties PROPS = new Cafe24Properties(
            "testmall", "cid", "csec",
            "https://app.example/oauth/cafe24/callback",
            "mall.read_product,mall.read_order", "2025-03-01",
            "test-token-key", "");

    RestClient.Builder http = RestClient.builder();
    MockRestServiceServer server;
    Cafe24OAuthService service;

    @BeforeAll
    static void migrate() {
        var ds = new DriverManagerDataSource(
                pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        jdbc = new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).load().migrate();
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM cafe24_token");
        jdbc.update("DELETE FROM oauth_state");
        server = MockRestServiceServer.bindTo(http).build();
        service = new Cafe24OAuthService(jdbc, PROPS, http,
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void authorizeRequestBuildsUrlAndStoresState() {
        var req = service.authorizeRequest();

        assertThat(req.url()).startsWith(
                "https://testmall.cafe24api.com/api/v2/oauth/authorize?");
        assertThat(req.url()).contains("response_type=code",
                "client_id=cid", "state=" + req.state(),
                "scope=mall.read_product%2Cmall.read_order");
        assertThat(req.url()).contains("redirect_uri=https%3A%2F%2Fapp.example");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM oauth_state WHERE state = ?",
                Integer.class, req.state())).isEqualTo(1);
        assertThat(req.url()).doesNotContain("csec");
    }

    @Test
    void authorizeRequestIssuesDistinctStates() {
        var a = service.authorizeRequest();
        var b = service.authorizeRequest();
        assertThat(a.state()).isNotEqualTo(b.state());
    }

    @Test
    void callbackRejectsUnknownOrConsumedState() {
        assertThatThrownBy(() -> service.handleCallback("code", "bogus"))
                .isInstanceOf(Cafe24OAuthException.class)
                .hasMessageContaining("BAD_STATE");

        // 사용된 state는 재사용 불가
        var req = service.authorizeRequest();
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andRespond(withSuccess(tokenJson(), MediaType.APPLICATION_JSON));
        service.handleCallback("code", req.state());
        assertThatThrownBy(() -> service.handleCallback("code2", req.state()))
                .isInstanceOf(Cafe24OAuthException.class)
                .hasMessageContaining("BAD_STATE");
    }

    @Test
    void callbackExchangesCodeWithBasicAuthAndStoresTokens() {
        var req = service.authorizeRequest();
        String expectedBasic = "Basic " + Base64.getEncoder()
                .encodeToString("cid:csec".getBytes());

        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", expectedBasic))
                .andExpect(content().string(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString(
                                "grant_type=authorization_code"),
                        org.hamcrest.Matchers.containsString("code=authcode1"),
                        org.hamcrest.Matchers.containsString(
                                "redirect_uri="))))
                .andRespond(withSuccess(tokenJson(), MediaType.APPLICATION_JSON));

        var result = service.handleCallback("authcode1", req.state());

        assertThat(result.get("status")).isEqualTo("connected");
        var row = jdbc.queryForMap("SELECT * FROM cafe24_token");
        assertThat(row.get("mall_id")).isEqualTo("testmall");
        // 저장은 암호문 — 복호화하면 AT-1/RT-1
        assertThat(String.valueOf(row.get("access_token"))).startsWith("v1:");
        assertThat(service.accessToken()).isEqualTo("AT-1");
        // 응답에는 토큰 자체가 노출되지 않는다
        assertThat(result.toString()).doesNotContain("AT-1", "RT-1");
    }

    @Test
    void statusMasksTokens() {
        seedToken("AT-x", "RT-x",
                Instant.parse("2026-01-01T01:00:00Z"),
                Instant.parse("2026-01-14T00:00:00Z"));

        var st = service.status();
        assertThat(st.get("connected")).isEqualTo(true);
        assertThat(st.get("mallId")).isEqualTo("testmall");
        assertThat(st.toString()).doesNotContain("AT-x", "RT-x", "csec");
    }

    @Test
    void refreshRotatesAndPersistsNewTokens() {
        seedToken("AT-old", "RT-old",
                Instant.parse("2026-01-01T01:00:00Z"),
                Instant.parse("2026-01-14T00:00:00Z"));

        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString(
                                "grant_type=refresh_token"),
                        org.hamcrest.Matchers.containsString(
                                "refresh_token=RT-old"))))
                .andRespond(withSuccess(
                        tokenJson("AT-new", "RT-new"), MediaType.APPLICATION_JSON));

        var res = service.refresh();

        assertThat(res.get("status")).isEqualTo("refreshed");
        var row = jdbc.queryForMap("SELECT * FROM cafe24_token");
        // 회전된 토큰은 암호문으로 저장되고 복호화하면 새 값
        assertThat(String.valueOf(row.get("access_token"))).startsWith("v1:");
        assertThat(service.accessToken()).isEqualTo("AT-new");
    }

    @Test
    void refreshFailureSignalsReauth() {
        seedToken("AT-old", "RT-dead",
                Instant.parse("2026-01-01T01:00:00Z"),
                Instant.parse("2026-01-14T00:00:00Z"));

        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST));

        assertThatThrownBy(service::refresh)
                .isInstanceOf(Cafe24OAuthException.class)
                .hasMessageContaining("REAUTH_REQUIRED");
    }

    @Test
    void verifyWithoutTokenReportsNotConnected() {
        var res = service.verifyMallApi();
        assertThat(res.get("status")).isEqualTo("not_connected");
    }

    @Test
    void verifyCallsMallApiAndRefreshesOnceOn401() {
        seedToken("AT-exp", "RT-ok",
                Instant.parse("2026-01-01T01:00:00Z"),
                Instant.parse("2026-01-14T00:00:00Z"));

        // 첫 호출 401 → 갱신 → 재시도 성공
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/admin/products?limit=1"))
                .andExpect(header("Authorization", "Bearer AT-exp"))
                .andExpect(header("X-Cafe24-Api-Version", "2025-03-01"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andRespond(withSuccess(
                        tokenJson("AT-fresh", "RT-fresh"),
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/admin/products?limit=1"))
                .andExpect(header("Authorization", "Bearer AT-fresh"))
                .andRespond(withSuccess(
                        "{\"products\":[]}",
                        MediaType.APPLICATION_JSON));

        var res = service.verifyMallApi();
        assertThat(res.get("status")).isEqualTo("ok");
        assertThat(res.get("upstreamStatus")).isEqualTo(200);
    }

    @Test
    void expiredStateIsRejected() {
        var req = service.authorizeRequest();
        // 서비스는 고정 Clock(2026-01-01) 사용 — 그 기준으로 만료시킨다
        jdbc.update("UPDATE oauth_state SET created_at = ? WHERE state = ?",
                java.sql.Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")
                        .minus(Duration.ofMinutes(11))),
                req.state());

        assertThatThrownBy(() -> service.handleCallback("code", req.state()))
                .isInstanceOf(Cafe24OAuthException.class)
                .hasMessageContaining("BAD_STATE");
    }

    @Test
    void nonHttpsRedirectUriIsRejected() {
        var insecure = new Cafe24Properties("testmall", "cid", "csec",
                "http://app.example/cb", "mall.read_product", "2025-03-01",
                "k", "");
        var svc = new Cafe24OAuthService(jdbc, insecure, http,
                Clock.systemUTC());
        assertThatThrownBy(svc::authorizeRequest)
                .isInstanceOf(Cafe24OAuthException.class)
                .hasMessageContaining("HTTPS");
    }

    @Test
    void malformedMallIdIsRejected() {
        var evil = new Cafe24Properties("a.evil.com/x", "cid", "csec",
                "https://app.example/cb", "mall.read_product", "2025-03-01",
                "k", "");
        var svc = new Cafe24OAuthService(jdbc, evil, http, Clock.systemUTC());
        assertThatThrownBy(svc::authorizeRequest)
                .isInstanceOf(Cafe24OAuthException.class);
    }

    @Test
    void tokensAreStoredEncrypted() {
        var req = service.authorizeRequest();
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andRespond(withSuccess(tokenJson(), MediaType.APPLICATION_JSON));
        service.handleCallback("code", req.state());

        var row = jdbc.queryForMap("SELECT * FROM cafe24_token");
        assertThat(row.get("access_token")).isNotEqualTo("AT-1");
        assertThat(String.valueOf(row.get("access_token"))).startsWith("v1:");
        assertThat(row.get("refresh_token")).isNotEqualTo("RT-1");
        // 서비스는 복호화된 값을 본다
        assertThat(service.accessToken()).isEqualTo("AT-1");
    }

    @Test
    void offsetLessTimestampParsesAsKst() {
        var req = service.authorizeRequest();
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andRespond(withSuccess(
                        "{\"access_token\":\"AT\",\"refresh_token\":\"RT\","
                                + "\"expires_at\":\"2026-01-01T02:00:00.000\"}",
                        MediaType.APPLICATION_JSON));
        service.handleCallback("code", req.state());

        var row = jdbc.queryForMap("SELECT expires_at FROM cafe24_token");
        // 오프셋 없는 시각은 KST(+09:00)로 해석 → UTC 2025-12-31T17:00Z
        assertThat(((java.sql.Timestamp) row.get("expires_at")).toInstant())
                .isEqualTo(Instant.parse("2025-12-31T17:00:00Z"));
    }

    @Test
    void concurrentRefreshDoesNotDoubleRotate() throws Exception {
        seedToken("AT-old", "RT-old",
                Instant.parse("2026-01-01T01:00:00Z"),
                Instant.parse("2026-01-14T00:00:00Z"));
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andRespond(withSuccess(
                        tokenJson("AT-new", "RT-new"), MediaType.APPLICATION_JSON));

        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var results = new java.util.concurrent.CopyOnWriteArrayList<Object>();
        var latch = new java.util.concurrent.CountDownLatch(1);
        for (int i = 0; i < 2; i++) {
            pool.submit(() -> {
                try {
                    latch.await();
                    results.add(service.refresh());
                } catch (Exception e) {
                    results.add(e);
                }
            });
        }
        latch.countDown();
        pool.shutdown();
        pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS);

        // 두 번째 호출은 회전된 토큰을 보고 재호출 없이 성공 처리
        assertThat(results).allSatisfy(r -> assertThat(r)
                .isInstanceOf(Map.class));
        server.verify(); // 기대한 upstream 호출은 정확히 1회
    }

    @Test
    void failedExchangeKeepsStateForRetry() {
        var req = service.authorizeRequest();
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST));

        assertThatThrownBy(() -> service.handleCallback("code", req.state()))
                .isInstanceOf(Cafe24OAuthException.class)
                .hasMessageContaining("TOKEN_EXCHANGE_FAILED");
        // state가 남아 있어 새 코드로 재시도 가능
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM oauth_state WHERE state = ?",
                Integer.class, req.state())).isEqualTo(1);
    }

    @Test
    void verifyRefreshFailureMapsToNeedsReauth() {
        seedToken("AT-exp", "RT-dead",
                Instant.parse("2026-01-01T01:00:00Z"),
                Instant.parse("2026-01-14T00:00:00Z"));
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/admin/products?limit=1"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST));

        var res = service.verifyMallApi();
        assertThat(res.get("status")).isEqualTo("needs_reauth");
    }

    @Test
    void missingRefreshTokenFailsExchange() {
        var req = service.authorizeRequest();
        server.expect(requestTo(
                "https://testmall.cafe24api.com/api/v2/oauth/token"))
                .andRespond(withSuccess(
                        "{\"access_token\":\"AT\",\"expires_at\":"
                                + "\"2026-01-01T02:00:00.000+00:00\"}",
                        MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> service.handleCallback("code", req.state()))
                .isInstanceOf(Cafe24OAuthException.class)
                .hasMessageContaining("TOKEN_EXCHANGE_FAILED");
    }

    private void seedToken(String at, String rt, Instant exp, Instant rtExp) {
        jdbc.update("INSERT INTO cafe24_token"
                        + "(mall_id, access_token, refresh_token, scope,"
                        + " expires_at, refresh_token_expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                "testmall", at, rt, PROPS.scopes(),
                java.sql.Timestamp.from(exp), java.sql.Timestamp.from(rtExp));
    }

    private static String tokenJson() {
        return tokenJson("AT-1", "RT-1");
    }

    private static String tokenJson(String at, String rt) {
        return "{\"access_token\":\"" + at + "\",\"token_type\":\"Bearer\","
                + "\"expires_at\":\"2026-01-01T02:00:00.000+00:00\","
                + "\"refresh_token\":\"" + rt + "\","
                + "\"refresh_token_expires_at\":\"2026-01-15T00:00:00.000+00:00\","
                + "\"mall_id\":\"testmall\",\"user_id\":\"u\","
                + "\"scopes\":\"mall.read_product,mall.read_order\","
                + "\"issued_at\":\"2026-01-01T00:00:00.000+00:00\"}";
    }
}
