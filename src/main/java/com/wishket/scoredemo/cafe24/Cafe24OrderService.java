package com.wishket.scoredemo.cafe24;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

/**
 * 카페24 주문 조회 (M4-3). 읽기 전용 — 주문 생성·상태 변경은 테스트몰
 * 쇼핑몰/관리자에서 수동으로 하고, 이 서비스는 상태를 읽어 응답 형식을
 * 증빙한다. upstream 주문 응답에는 구매자 개인정보가 섞일 수 있으므로
 * 화이트리스트 필드만 반환한다.
 */
@Service
public class Cafe24OrderService {

    /** 응답에 실을 수 있는 필드 화이트리스트(개인정보·주소·연락처 제외).
     *  카페24 버전별 필드명 변형을 후보로 둔다 — 실제 주문 도착 시
     *  첫 응답에서 교정한다(테스트 fixture로 고정됨). */
    private static final List<String> SAFE_FIELDS = List.of(
            "order_id", "shop_no", "order_status", "order_status_code",
            "payment_status", "payment_method", "payment_method_name",
            "order_price_amount", "payment_amount", "actual_order_amount",
            "currency", "paid", "canceled", "cancelled",
            "paid_date", "payment_date", "order_date", "created_date",
            "updated_date", "cancelled_date", "cancel_date",
            "refund_status", "is_refunded", "refund_amount",
            "billing_code", "items_count");

    private final Cafe24Properties props;
    private final Cafe24OAuthService oauth;
    private final RestClient http;

    public Cafe24OrderService(Cafe24Properties props, Cafe24OAuthService oauth,
                              RestClient.Builder httpBuilder) {
        this.props = props;
        this.oauth = oauth;
        this.http = httpBuilder.build();
    }

    /** 주문 목록. upstream은 start_date+end_date 또는 order_id를 요구한다. */
    public Map<String, Object> listOrders(String startDate, String endDate,
                                          int limit) {
        if (!validDate(startDate) || !validDate(endDate)) {
            throw new Cafe24OAuthException("BAD_DATE_RANGE",
                    "start_date/end_date는 YYYY-MM-DD 형식");
        }
        String path = "/orders?start_date=" + enc(startDate) + "&end_date="
                + enc(endDate) + "&limit=" + Math.min(Math.max(limit, 1), 100);
        var r = call(HttpMethod.GET, path, null);
        requireOk(r.status(), r.body());
        List<Map<String, Object>> out = new ArrayList<>();
        Object orders = r.body() == null ? null : r.body().get("orders");
        if (orders instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    out.add(sanitize(m));
                }
            }
        }
        return Map.of("count", out.size(), "orders", out);
    }

    /** 주문 단건 조회. */
    public Map<String, Object> getOrder(String orderId) {
        var r = call(HttpMethod.GET, "/orders?order_id=" + enc(orderId), null);
        requireOk(r.status(), r.body());
        Object orders = r.body() == null ? null : r.body().get("orders");
        if (orders instanceof List<?> list && !list.isEmpty()
                && list.get(0) instanceof Map<?, ?> m) {
            return Map.of("order", sanitize(m));
        }
        return Map.of("order", Map.of());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sanitize(Map<?, ?> order) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String f : SAFE_FIELDS) {
            Object v = order.get(f);
            if (v != null) {
                out.put(f, v);
            }
        }
        // 항목의 상품 번호·수량만 통과시킨다(이름·옵션·주소 제외)
        Object items = order.get("items");
        if (items instanceof List<?> list) {
            List<Map<String, Object>> slim = new ArrayList<>();
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    for (String f : new String[]{"product_no",
                            "custom_product_code", "quantity",
                            "order_status"}) {
                        Object v = m.get(f);
                        if (v != null) {
                            item.put(f, v);
                        }
                    }
                    slim.add(item);
                }
            }
            out.put("items", slim);
        }
        return out;
    }

    private void requireOk(int status, Map<String, Object> body) {
        if (status >= 200 && status < 300) {
            return;
        }
        String code = body == null ? null
                : nestedCode(body.get("error"));
        throw new Cafe24OAuthException(
                "UPSTREAM_" + status + (code == null ? "" : "_" + code),
                "upstream 오류");
    }

    private String nestedCode(Object error) {
        if (error instanceof Map<?, ?> m) {
            Object c = m.get("code");
            return c == null ? null : String.valueOf(c);
        }
        return null;
    }

    /** Bearer 호출 — 상품 서비스와 같은 계약: 401 갱신 후 1회 재시도, 429는
     *  Retry-After를 존중하되 읽기 경로라 1회만 백오프 후 포기한다. */
    private Resp call(HttpMethod method, String path, Object body) {
        boolean retried401 = false;
        boolean waited429 = false;
        while (true) {
            var r = raw(method, path, body, oauth.accessToken());
            if (r.status() == 401) {
                if (retried401) {
                    throw new Cafe24OAuthException("REAUTH_REQUIRED",
                            "갱신 후에도 401 — 재설치 필요");
                }
                retried401 = true;
                oauth.refresh();
                continue;
            }
            if (r.status() == 429) {
                if (waited429) {
                    throw new Cafe24OAuthException("RATE_LIMITED",
                            "429 — 재시도 소진");
                }
                waited429 = true;
                String ra = r.headers() == null ? null
                        : r.headers().getFirst("Retry-After");
                long wait = 1000;
                try {
                    if (ra != null) {
                        wait = Math.max(0, Math.min(
                                Long.parseLong(ra.trim()) * 1000, 10_000));
                    }
                } catch (NumberFormatException ignored) {
                }
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new Cafe24OAuthException("UPSTREAM_ERROR",
                            "재시도 중단");
                }
                continue;
            }
            return r;
        }
    }

    private Resp raw(HttpMethod method, String path, Object body,
                     String token) {
        String url = "https://" + props.mallId() + ".cafe24api.com/api/v2/admin"
                + path;
        var spec = http.method(method).uri(url)
                .header("Authorization", "Bearer " + token)
                .header("X-Cafe24-Api-Version", props.apiVersion());
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        try (var res = spec.exchange((req, resp) -> resp, false)) {
            int status = res.getStatusCode().value();
            Map<String, Object> parsed = null;
            try {
                parsed = res.bodyTo(Map.class);
            } catch (Exception ignored) {
            }
            return new Resp(status, parsed, res.getHeaders());
        } catch (java.io.IOException e) {
            throw new Cafe24OAuthException("UPSTREAM_ERROR", "I/O 실패");
        }
    }

    private static boolean validDate(String v) {
        return v != null && v.matches("\\d{4}-\\d{2}-\\d{2}");
    }

    private static String enc(String v) {
        return v == null ? ""
                : java.net.URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    private record Resp(int status, Map<String, Object> body,
                        HttpHeaders headers) {}
}
