package com.wishket.scoredemo.cafe24;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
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
 * M4-3: 카페24 주문 조회 — 날짜 범위 필수, 화이트리스트 정제,
 * 401→갱신→재시도, upstream 오류 코드 보존.
 */
@Testcontainers(disabledWithoutDocker = true)
class Cafe24OrderServiceTest {

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate jdbc;

    static final Cafe24Properties PROPS = new Cafe24Properties(
            "testmall", "cid", "csec",
            "https://app.example/oauth/cafe24/callback",
            "mall.read_order", "2026-09-01", "test-token-key", "");

    static final String ORDERS =
            "https://testmall.cafe24api.com/api/v2/admin/orders";

    RestClient.Builder http = RestClient.builder();
    MockRestServiceServer server;
    Cafe24OrderService service;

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
        jdbc.update("""
                INSERT INTO cafe24_token (mall_id, access_token, refresh_token,
                        scope, expires_at, refresh_token_expires_at)
                VALUES ('testmall', 'AT-1', 'RT-1', 'mall.read_order',
                        now() + interval '1 hour', now() + interval '13 days')
                """);
        server = MockRestServiceServer.bindTo(http).build();
        var oauth = new Cafe24OAuthService(jdbc, PROPS, http,
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        service = new Cafe24OrderService(PROPS, oauth, http);
    }

    @Test
    void listOrdersSanitizesPii() {
        server.expect(requestTo(ORDERS_WITH_RANGE()))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer AT-1"))
                .andExpect(header("X-Cafe24-Api-Version", "2026-09-01"))
                .andRespond(withSuccess("""
                        {"orders":[{"order_id":"20260928-0000001",
                        "order_status":"N","payment_method_name":"무통장입금",
                        "paid_date":"2026-09-28T10:00:00+09:00",
                        "order_price_amount":"10000.00",
                        "member_name":"홍길동","phone":"010-1234-5678",
                        "shipping_address":"서울시 어딘가 1-1",
                        "items":[{"product_no":11,
                        "custom_product_code":"DEMO-PROD-SCORE-001",
                        "quantity":1,"buyer_name":"홍길동"}]}]}
                        """, MediaType.APPLICATION_JSON));

        var res = service.listOrders("2026-09-01", "2026-09-29", 10);

        @SuppressWarnings("unchecked")
        var orders = (List<Map<String, Object>>) res.get("orders");
        assertThat(orders).hasSize(1);
        var order = orders.get(0);
        assertThat(order).containsEntry("order_id", "20260928-0000001");
        assertThat(order).doesNotContainKeys(
                "member_name", "phone", "shipping_address");
        @SuppressWarnings("unchecked")
        var items = (List<Map<String, Object>>) order.get("items");
        assertThat(items.get(0)).containsEntry("product_no", 11)
                .doesNotContainKey("buyer_name");
        server.verify();
    }

    private static String ORDERS_WITH_RANGE() {
        return ORDERS + "?start_date=2026-09-01&end_date=2026-09-29&limit=10";
    }

    @Test
    void listOrdersEmpty() {
        server.expect(requestTo(ORDERS_WITH_RANGE()))
                .andRespond(withSuccess("{\"orders\":[]}",
                        MediaType.APPLICATION_JSON));
        var res = service.listOrders("2026-09-01", "2026-09-29", 10);
        assertThat(res.get("count")).isEqualTo(0);
    }

    @Test
    void invalidDateRangeIsRejectedBeforeUpstream() {
        assertThatThrownBy(() -> service.listOrders(null, null, 5))
                .isInstanceOf(Cafe24OAuthException.class)
                .hasMessageContaining("BAD_DATE_RANGE");
        assertThatThrownBy(() -> service.listOrders("2026/01/01", "x", 5))
                .isInstanceOf(Cafe24OAuthException.class)
                .hasMessageContaining("BAD_DATE_RANGE");
        server.verify(); // upstream 호출 0건
    }

    @Test
    void upstream422PreservesCode() {
        server.expect(requestTo(ORDERS_WITH_RANGE()))
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"code\":422,\"message\":\"Date range required\"}}"));
        assertThatThrownBy(() -> service.listOrders("2026-09-01", "2026-09-29", 10))
                .isInstanceOf(Cafe24OAuthException.class)
                .hasMessageContaining("UPSTREAM_422_422");
    }

    @Test
    void getOrderById() {
        server.expect(requestTo(ORDERS + "?order_id=20260928-0000001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"orders":[{"order_id":"20260928-0000001",
                        "order_status":"N"}]}
                        """, MediaType.APPLICATION_JSON));
        var res = service.getOrder("20260928-0000001");
        @SuppressWarnings("unchecked")
        var order = (Map<String, Object>) res.get("order");
        assertThat(order).containsEntry("order_id", "20260928-0000001");
    }
}
