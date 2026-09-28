package com.wishket.scoredemo.cafe24;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongConsumer;
import java.util.function.Predicate;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

/**
 * M4-2: 합성 악보 상품을 카페24 Admin API로 등록·조회·갱신·정리한다.
 * 자체 외부키는 upstream의 custom_product_code에 싣고, 반환된 product_no는
 * cafe24_product_map에 저장해 같은 피드를 재처리해도 중복 상품이 생기지
 * 않게 한다. 429는 제한된 백오프 재시도, 401은 토큰 갱신 후 1회 재시도한다.
 *
 * 동시성: 항목별 pg_try_advisory_xact_lock으로 검색→생성→매핑 구간을
 * 직렬화한다(인스턴스가 늘어나도 동일 외부키의 중복 생성을 막는다).
 * cleanup으로 deleted/hidden 처리된 매핑은 tombstone — sync가 자동으로
 * 부활시키지 않는다(재등록은 매핑 행 삭제 후).
 */
@Service
public class Cafe24ProductService {

    /** 한 upstream 호출당 최대 429 재시도 수 */
    static final int MAX_429_ATTEMPTS = 3;
    /** Retry-After가 없을 때의 기본 백오프(시도 횟수만큼 곱한다) */
    static final Duration BASE_BACKOFF = Duration.ofMillis(500);
    /** Retry-After가 아무리 커도 이 값까지만 기다린다 */
    static final Duration MAX_BACKOFF = Duration.ofSeconds(10);
    /** 상품 동기화 기본/최대 건수 — M4-2 요구는 합성 상품 1~3건 */
    static final int MAX_FEED = 3;

    public record ProductFeed(String externalKey, String productId,
                              int assetVersion, String name,
                              String description, String price) {}

    /** 카페24 custom_product_code(최대 40자)에 싣는 자체 외부키. */
    public static String externalKey(String productId) {
        return "DEMO-" + productId.toUpperCase(Locale.ROOT);
    }

    private final JdbcTemplate jdbc;
    private final Cafe24Properties props;
    private final RestClient http;
    private final Cafe24OAuthService oauth;
    private final LongConsumer sleepMillis;

    @org.springframework.beans.factory.annotation.Autowired
    public Cafe24ProductService(JdbcTemplate jdbc, Cafe24Properties props,
                                RestClient.Builder httpBuilder,
                                Cafe24OAuthService oauth) {
        this(jdbc, props, httpBuilder, oauth, ms -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    Cafe24ProductService(JdbcTemplate jdbc, Cafe24Properties props,
                         RestClient.Builder httpBuilder,
                         Cafe24OAuthService oauth, LongConsumer sleepMillis) {
        this.jdbc = jdbc;
        this.props = props;
        this.http = httpBuilder.build();
        this.oauth = oauth;
        this.sleepMillis = sleepMillis;
    }

    /** asset 테이블에서 상품별 최신 원본 버전을 읽어 합성 상품 피드를 만든다. */
    public List<ProductFeed> feedFromAssets(int limit) {
        return feedFromAssets(limit, productId -> true);
    }

    /** 공개 데모처럼 허용된 상품만 보여줄 때, 제한 건수 전에 필터링한다. */
    public List<ProductFeed> feedFromAssets(int limit,
                                            Predicate<String> allowedProductId) {
        var rows = jdbc.queryForList(
                "SELECT DISTINCT ON (product_id) product_id, version "
                        + "FROM asset ORDER BY product_id, version DESC");
        var feed = new ArrayList<ProductFeed>();
        for (var r : rows.stream()
                .filter(row -> allowedProductId.test(
                        String.valueOf(row.get("product_id"))))
                .limit(Math.min(limit, MAX_FEED)).toList()) {
            String pid = String.valueOf(r.get("product_id"));
            int v = ((Number) r.get("version")).intValue();
            feed.add(new ProductFeed(externalKey(pid), pid, v,
                    "[DEMO] 합성 악보 " + pid,
                    "DEMO 합성 상품 — 실제 출판사 상품 아님 (asset v" + v + ")",
                    "10000.00"));
        }
        return feed;
    }

    /** 항목별 멱등 upsert. 한 항목 실패가 다른 항목을 막지 않는다. */
    public Map<String, Object> sync(List<ProductFeed> feed) {
        int created = 0, updated = 0, unchanged = 0, skipped = 0;
        var failed = new ArrayList<Map<String, Object>>();
        for (var item : feed) {
            try {
                switch (syncOne(item)) {
                    case "created" -> created++;
                    case "updated" -> updated++;
                    case "skipped" -> skipped++;
                    default -> unchanged++;
                }
            } catch (Cafe24OAuthException e) {
                mark(item, null, "failed", e.code());
                failed.add(Map.of("externalKey", item.externalKey(),
                        "code", e.code()));
            }
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("created", created);
        out.put("updated", updated);
        out.put("unchanged", unchanged);
        out.put("skipped", skipped);
        out.put("failed", failed);
        return out;
    }

    private String syncOne(ProductFeed item) {
        // DataSource 없는 컨텍스트(예: 헬스 테스트)에서도 빈 생성이
        // 성공하도록 트랜잭션은 첫 사용 시점에 만든다
        var tx = new TransactionTemplate(
                new DataSourceTransactionManager(jdbc.getDataSource()));
        return tx.execute(status -> {
            // 같은 외부키의 동기화를 직렬화 — 검색~생성 사이의 경합으로
            // upstream에 중복 상품이 생기는 것을 막는다. 트랜잭션 종료 시
            // 잠금은 자동 해제된다.
            Boolean locked = jdbc.queryForObject(
                    "SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))",
                    Boolean.class, item.externalKey());
            if (!Boolean.TRUE.equals(locked)) {
                throw new Cafe24OAuthException("SYNC_IN_PROGRESS",
                        "같은 외부키의 동기화가 진행 중");
            }

            var map = mapRow(item.externalKey());
            String st = map == null ? null : String.valueOf(map.get("status"));
            if ("deleted".equals(st) || "hidden".equals(st)) {
                return "skipped"; // 정리된 상품은 sync가 부활시키지 않는다
            }
            Long productNo = map == null ? null : toLong(map.get("product_no"));
            Map<String, Object> upstream = null;

            if (productNo != null) {
                var r = call(HttpMethod.GET, "/products/" + productNo, null);
                if (r.status() == 404) {
                    productNo = null; // upstream에서 삭제됨 — 재검색으로 이어감
                } else {
                    upstream = product(requireOk(r));
                }
            }
            if (productNo == null) {
                upstream = searchByCode(item.externalKey());
                if (upstream != null) {
                    productNo = toLong(upstream.get("product_no"));
                    if (productNo == null) {
                        throw new Cafe24OAuthException("UPSTREAM_MALFORMED",
                                "검색 결과에 product_no 없음");
                    }
                }
            }
            if (productNo == null) {
                var r = call(HttpMethod.POST, "/products", request(item));
                productNo = toLong(product(requireOk(r)).get("product_no"));
                if (productNo == null) {
                    // 201인데 product_no가 없으면 다음 sync가 재생성해
                    // upstream 중복이 생긴다 — 실패로 처리
                    throw new Cafe24OAuthException("UPSTREAM_MALFORMED",
                            "생성 응답에 product_no 없음");
                }
                mark(item, productNo, "registered", null);
                return "created";
            }
            if (needsUpdate(upstream, item)) {
                requireOk(call(HttpMethod.PUT, "/products/" + productNo,
                        request(item)));
                mark(item, productNo, "updated", null);
                return "updated";
            }
            mark(item, productNo, "unchanged", null);
            return "unchanged";
        });
    }

    /** custom_product_code 검색은 부분일치 — 완전 일치 항목만 채택한다. */
    private Map<String, Object> searchByCode(String key) {
        var r = call(HttpMethod.GET,
                "/products?custom_product_code=" + key, null);
        var products = requireOk(r).get("products");
        if (!(products instanceof List<?> list)) {
            return null;
        }
        var exact = list.stream().filter(Map.class::isInstance)
                .map(m -> cast(m))
                .filter(m -> key.equals(str(m.get("custom_product_code"))))
                .toList();
        if (exact.size() > 1) {
            throw new Cafe24OAuthException("MAP_CONFLICT",
                    "동일 custom_product_code가 복수 상품에 존재");
        }
        return exact.isEmpty() ? null : exact.get(0);
    }

    /** mapped 상품 전부 정리: DELETE 시도 → 실패 시 display/selling=F로 비노출. */
    public Map<String, Object> cleanup() {
        int deleted = 0, hidden = 0;
        var failed = new ArrayList<Map<String, Object>>();
        var rows = jdbc.queryForList(
                "SELECT * FROM cafe24_product_map"
                        + " WHERE product_no IS NOT NULL"
                        + " AND status NOT IN ('deleted')");
        for (var row : rows) {
            String key = String.valueOf(row.get("external_key"));
            long no = toLong(row.get("product_no"));
            try {
                var r = call(HttpMethod.DELETE, "/products/" + no, null);
                if (r.status() == 404 || ok(r.status())) {
                    markStatus(key, "deleted");
                    deleted++;
                    continue;
                }
            } catch (Cafe24OAuthException e) {
                if ("REAUTH_REQUIRED".equals(e.code())) {
                    failed.add(Map.of("externalKey", key, "code", e.code()));
                    markFailed(key, e.code());
                    continue;
                }
            }
            // 삭제 불가 → 비노출로 정리
            try {
                var hide = Map.<String, Object>of("request",
                        Map.of("display", "F", "selling", "F"));
                var r = call(HttpMethod.PUT, "/products/" + no, hide);
                if (ok(r.status())) {
                    markStatus(key, "hidden");
                    hidden++;
                } else if (r.status() == 404) {
                    markStatus(key, "deleted");
                    deleted++;
                } else {
                    String code = upstreamCode("UPSTREAM_" + r.status(), r);
                    markFailed(key, code);
                    failed.add(Map.of("externalKey", key, "code", code));
                }
            } catch (Cafe24OAuthException e) {
                markFailed(key, e.code());
                failed.add(Map.of("externalKey", key, "code", e.code()));
            }
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("deleted", deleted);
        out.put("hidden", hidden);
        out.put("failed", failed);
        return out;
    }

    /** 로컬 매핑 목록 — 토큰·시크릿 없이 식별자와 상태만. */
    public List<Map<String, Object>> mappings() {
        return jdbc.queryForList(
                        "SELECT * FROM cafe24_product_map ORDER BY external_key")
                .stream().map(r -> {
                    var m = new LinkedHashMap<String, Object>();
                    m.put("externalKey", r.get("external_key"));
                    m.put("productId", r.get("product_id"));
                    m.put("assetVersion", r.get("asset_version"));
                    m.put("productNo", r.get("product_no"));
                    m.put("status", r.get("status"));
                    m.put("lastError", r.get("last_error"));
                    m.put("updatedAt", String.valueOf(r.get("updated_at")));
                    return (Map<String, Object>) m;
                }).toList();
    }

    // ---------- upstream 호출 ----------

    private record Resp(int status, Map<String, Object> body,
                        HttpHeaders headers) {}

    /** Bearer 호출. 401이면 갱신 후 1회만 재시도하고, 429는 Retry-After
     *  백오프로 MAX_429_ATTEMPTS까지 재시도한다(두 예산은 분리). */
    private Resp call(HttpMethod method, String path, Object body) {
        boolean retried401 = false;
        int attempts429 = 0;
        while (true) {
            var r = raw(method, path, body, oauth.accessToken());
            if (r.status() == 401) {
                if (retried401) {
                    throw new Cafe24OAuthException("REAUTH_REQUIRED",
                            "갱신 후에도 401 — 재설치 필요");
                }
                retried401 = true;
                oauth.refresh(); // 실패 시 REAUTH_REQUIRED
                continue;
            }
            if (r.status() == 429) {
                if (++attempts429 >= MAX_429_ATTEMPTS) {
                    throw new Cafe24OAuthException("RATE_LIMITED",
                            "429 — 재시도 소진");
                }
                sleepMillis.accept(backoffMillis(r.headers(), attempts429));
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
            // 오류 응답도 {"error":{"code",...}} JSON이므로 파싱을 시도한다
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

    private long backoffMillis(HttpHeaders headers, int attempt) {
        String ra = headers == null ? null : headers.getFirst("Retry-After");
        if (ra != null) {
            try {
                long ms = Duration.ofSeconds(Long.parseLong(ra.trim()))
                        .toMillis();
                return Math.min(ms, MAX_BACKOFF.toMillis());
            } catch (NumberFormatException ignored) {
            }
        }
        return Math.min(BASE_BACKOFF.toMillis() * attempt,
                MAX_BACKOFF.toMillis());
    }

    private static Map<String, Object> request(ProductFeed item) {
        // 카페24 쓰기 본문은 {"request": {...}} 봉투 — custom_product_code가
        // 자체 외부키(최대 40자), shop_no는 기본몰 1
        return Map.of("request", Map.of(
                "shop_no", 1,
                "product_name", item.name(),
                "description", item.description(),
                "price", item.price(),
                "supply_price", "0.00",
                "display", "T",
                "selling", "T",
                "custom_product_code", item.externalKey()));
    }

    private static boolean needsUpdate(Map<String, Object> upstream,
                                       ProductFeed item) {
        return !Objects.equals(str(upstream.get("product_name")), item.name())
                || !Objects.equals(str(upstream.get("description")),
                        item.description())
                || priceDiffers(upstream.get("price"), item.price())
                || !Objects.equals(str(upstream.get("display")), "T");
    }

    /** 가격은 숫자/문자 형식이 다를 수 있어 BigDecimal로 비교한다. */
    private static boolean priceDiffers(Object up, String want) {
        try {
            return new BigDecimal(str(up)).compareTo(new BigDecimal(want)) != 0;
        } catch (Exception e) {
            return !Objects.equals(str(up), want);
        }
    }

    // ---------- DB ----------

    private Map<String, Object> mapRow(String externalKey) {
        var rows = jdbc.queryForList(
                "SELECT * FROM cafe24_product_map WHERE external_key = ?",
                externalKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void mark(ProductFeed item, Long productNo, String status,
                      String lastError) {
        jdbc.update("INSERT INTO cafe24_product_map(external_key, product_id,"
                        + " asset_version, product_no, status, last_error) "
                        + "VALUES (?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (external_key) DO UPDATE SET "
                        + "product_id = EXCLUDED.product_id, "
                        + "asset_version = EXCLUDED.asset_version, "
                        + "product_no = COALESCE(EXCLUDED.product_no,"
                        + " cafe24_product_map.product_no), "
                        + "status = EXCLUDED.status, "
                        + "last_error = EXCLUDED.last_error, "
                        + "updated_at = now()",
                item.externalKey(), item.productId(), item.assetVersion(),
                productNo, status, lastError);
    }

    private void markStatus(String key, String status) {
        jdbc.update("UPDATE cafe24_product_map SET status = ?,"
                + " last_error = NULL, updated_at = now()"
                + " WHERE external_key = ?", status, key);
    }

    private void markFailed(String key, String code) {
        jdbc.update("UPDATE cafe24_product_map SET status = 'failed',"
                + " last_error = ?, updated_at = now()"
                + " WHERE external_key = ?", code, key);
    }

    // ---------- helpers ----------

    private static boolean ok(int status) {
        return status >= 200 && status < 300;
    }

    private static Map<String, Object> requireOk(Resp r) {
        if (!ok(r.status())) {
            throw new Cafe24OAuthException(upstreamCode(
                    "UPSTREAM_" + r.status(), r), "upstream " + r.status());
        }
        return r.body() == null ? Map.of() : r.body();
    }

    /** upstream 오류 본문의 error.code를 코드에 붙인다 — 원인 구분용.
     *  식별자만 취하고 message/more_info는 싣지 않는다. */
    private static String upstreamCode(String base, Resp r) {
        if (r.body() != null && r.body().get("error") instanceof Map<?, ?> e) {
            var c = e.get("code");
            if (c != null) {
                String clean = String.valueOf(c)
                        .replaceAll("[^A-Za-z0-9_-]", "");
                if (!clean.isEmpty()) {
                    return base + "_" + clean.substring(0,
                            Math.min(clean.length(), 40));
                }
            }
        }
        return base;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> product(Map<String, Object> body) {
        var p = body.get("product");
        return p instanceof Map ? (Map<String, Object>) p : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object o) {
        return (Map<String, Object>) o;
    }

    /** product_no는 숫자 또는 숫자 문자열로 올 수 있다. */
    private static Long toLong(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }
}
