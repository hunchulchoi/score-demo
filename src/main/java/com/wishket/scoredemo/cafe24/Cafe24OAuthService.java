package com.wishket.scoredemo.cafe24;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

/**
 * M4-1: 카페24 OAuth — 인가 URL/state, 코드→토큰 교환, 갱신·회전,
 * 만료·401 시 재인증 신호. 토큰은 AES-GCM으로 암호화해 cafe24_token에
 * 저장하고 로그·응답에 원문을 노출하지 않는다.
 */
@Service
public class Cafe24OAuthService {

    /** state 유효시간 — 콜백은 이 시간 안에 와야 한다 */
    static final Duration STATE_TTL = Duration.ofMinutes(10);
    /** 만료 이 임계 안에 들어오면 선제 갱신 */
    static final Duration REFRESH_MARGIN = Duration.ofSeconds(60);
    /** 직전 갱신 후 이 시간 안의 refresh 호출은 upstream을 치지 않는다
     *  (회전형 refresh token의 동시 갱신 충돌 방지) */
    static final Duration REFRESH_DEDUP = Duration.ofSeconds(5);
    /** 카페24 mall_id 호스트 문자셋 — 이 외 문자가 오면 거부 */
    private static final java.util.regex.Pattern MALL_ID =
            java.util.regex.Pattern.compile("^[a-z0-9][a-z0-9-]*$");
    /** 오프셋 없는 카페24 시각은 KST로 해석 */
    private static final ZoneOffset CAFE24_OFFSET = ZoneOffset.ofHours(9);

    private final JdbcTemplate jdbc;
    private final Cafe24Properties props;
    private final RestClient http;
    private final Clock clock;
    private final Object refreshLock = new Object();
    private Instant lastRefreshAt;

    public Cafe24OAuthService(JdbcTemplate jdbc, Cafe24Properties props,
                              RestClient.Builder httpBuilder, Clock clock) {
        this.jdbc = jdbc;
        this.props = props;
        this.http = httpBuilder.build();
        this.clock = clock;
    }

    public record AuthorizeRequest(String url, String state) {}

    /** 인가 URL을 만들고 단회용 state를 저장한다. */
    public AuthorizeRequest authorizeRequest() {
        requireConfigured();
        String state = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO oauth_state(state) VALUES (?)", state);
        jdbc.update("DELETE FROM oauth_state WHERE created_at < ?",
                java.sql.Timestamp.from(Instant.now(clock).minus(STATE_TTL)));

        String url = "https://" + props.mallId()
                + ".cafe24api.com/api/v2/oauth/authorize"
                + "?response_type=code"
                + "&client_id=" + enc(props.clientId())
                + "&state=" + enc(state)
                + "&redirect_uri=" + enc(props.redirectUri())
                + "&scope=" + enc(props.scopes());
        return new AuthorizeRequest(url, state);
    }

    /** 콜백: state 검증 → 코드→토큰 교환 → 저장 → state 소비.
     *  교환이 실패하면 state를 남겨 새 코드로 재시도할 수 있게 한다. */
    public Map<String, Object> handleCallback(String code, String state) {
        if (code == null || code.isBlank()) {
            throw new Cafe24OAuthException("MISSING_CODE", "인가 코드 없음");
        }
        var fresh = jdbc.queryForList(
                "SELECT state FROM oauth_state WHERE state = ? AND created_at > ?",
                String.class, state == null ? "" : state,
                java.sql.Timestamp.from(Instant.now(clock).minus(STATE_TTL)));
        if (fresh.isEmpty()) {
            throw new Cafe24OAuthException("BAD_STATE",
                    "알 수 없거나 만료된 state");
        }

        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("redirect_uri", props.redirectUri());
        Map<String, Object> token = tokenRequest(form);
        storeToken(token);
        jdbc.update("DELETE FROM oauth_state WHERE state = ?", state);
        return Map.of("status", "connected", "mallId", props.mallId(),
                "expiresAt", String.valueOf(token.get("expires_at")));
    }

    /** 연결 상태 — 토큰 원문 없이 메타만. */
    public Map<String, Object> status() {
        var rows = jdbc.queryForList("SELECT * FROM cafe24_token WHERE mall_id = ?",
                props.mallId());
        if (rows.isEmpty()) {
            return Map.of("connected", false, "mallId", props.mallId());
        }
        var r = rows.get(0);
        var out = new LinkedHashMap<String, Object>();
        out.put("connected", true);
        out.put("mallId", r.get("mall_id"));
        out.put("scope", r.get("scope"));
        out.put("expiresAt", String.valueOf(r.get("expires_at")));
        out.put("refreshExpiresAt", String.valueOf(r.get("refresh_token_expires_at")));
        return out;
    }

    /** 수동 갱신 — 카페24는 갱신마다 refresh_token도 회전시킨다.
     *  직렬화 + dedup으로 동시 갱신이 옛 refresh_token을 두 번 쓰는
     *  경합을 막는다(두 번째 요청은 방금 회전된 행을 보고 성공 처리). */
    public Map<String, Object> refresh() {
        synchronized (refreshLock) {
            var row = currentToken();
            if (lastRefreshAt != null && lastRefreshAt.plus(REFRESH_DEDUP)
                    .isAfter(Instant.now(clock))) {
                return Map.of("status", "refreshed",
                        "expiresAt", String.valueOf(row.get("expires_at")));
            }
            String rt = cipher().decrypt(String.valueOf(row.get("refresh_token")));
            Map<String, Object> token;
            try {
                var form = new LinkedMultiValueMap<String, String>();
                form.add("grant_type", "refresh_token");
                form.add("refresh_token", rt);
                token = tokenRequest(form);
            } catch (Cafe24OAuthException e) {
                // 다른 스레드/인스턴스가 이미 회전시켰으면 성공으로 간주
                var after = jdbc.queryForList(
                        "SELECT refresh_token FROM cafe24_token WHERE mall_id = ?",
                        props.mallId());
                if (!after.isEmpty() && !rt.equals(cipher().decrypt(
                        String.valueOf(after.get(0).get("refresh_token"))))) {
                    return Map.of("status", "refreshed");
                }
                throw new Cafe24OAuthException("REAUTH_REQUIRED",
                        "refresh 실패 — 재설치 필요");
            }
            storeToken(token);
            lastRefreshAt = Instant.now(clock);
            return Map.of("status", "refreshed",
                    "expiresAt", String.valueOf(token.get("expires_at")));
        }
    }

    /** 유효한 access token 반환 — 만료 임박/파싱 불가면 먼저 갱신한다. */
    String accessToken() {
        synchronized (refreshLock) {
            var row = currentToken();
            var exp = toInstant(row.get("expires_at"));
            if (exp == null
                    || exp.isBefore(Instant.now(clock).plus(REFRESH_MARGIN))) {
                refreshInternal(row);
                row = currentToken();
            }
            return cipher().decrypt(String.valueOf(row.get("access_token")));
        }
    }

    /** refreshLock을 잡은 상태에서만 호출 */
    private void refreshInternal(Map<String, Object> row) {
        String rt = cipher().decrypt(String.valueOf(row.get("refresh_token")));
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "refresh_token");
        form.add("refresh_token", rt);
        try {
            storeToken(tokenRequest(form));
            lastRefreshAt = Instant.now(clock);
        } catch (Cafe24OAuthException e) {
            var after = jdbc.queryForList(
                    "SELECT refresh_token FROM cafe24_token WHERE mall_id = ?",
                    props.mallId());
            if (after.isEmpty() || rt.equals(cipher().decrypt(
                    String.valueOf(after.get(0).get("refresh_token"))))) {
                throw new Cafe24OAuthException("REAUTH_REQUIRED",
                        "refresh 실패 — 재설치 필요");
            }
        }
    }

    /** 토큰으로 admin/products를 호출해 연동이 살아있는지 검증한다. 401이면
     *  갱신 후 한 번만 재시도하고, 그래도 실패하면 needs_reauth를 돌려준다.
     *  (admin/mall은 이 API 버전에 없는 경로 — 404 "No API found") */
    public Map<String, Object> verifyMallApi() {
        if (jdbc.queryForList("SELECT mall_id FROM cafe24_token WHERE mall_id = ?",
                props.mallId()).isEmpty()) {
            return Map.of("status", "not_connected");
        }
        try {
            return callMallApi(accessToken());
        } catch (Cafe24OAuthException e) {
            if ("REAUTH_REQUIRED".equals(e.code())) {
                return Map.of("status", "needs_reauth");
            }
            if (!"UPSTREAM_401".equals(e.code())) {
                throw e;
            }
        }
        try {
            refresh();
            return callMallApi(accessToken());
        } catch (Cafe24OAuthException e) {
            return Map.of("status", "needs_reauth", "detail", e.code());
        }
    }

    private Map<String, Object> callMallApi(String token) {
        String url = "https://" + props.mallId()
                + ".cafe24api.com/api/v2/admin/products?limit=1";
        int status;
        try (var res = http.get().uri(url)
                .header("Authorization", "Bearer " + token)
                .header("X-Cafe24-Api-Version", props.apiVersion())
                .exchange((req, resp) -> resp, false)) {
            status = res.getStatusCode().value();
        } catch (java.io.IOException e) {
            throw new Cafe24OAuthException("UPSTREAM_ERROR", "I/O 실패");
        }
        if (status == 401) {
            throw new Cafe24OAuthException("UPSTREAM_401", "upstream 401");
        }
        if (status < 200 || status >= 300) {
            throw new Cafe24OAuthException("UPSTREAM_ERROR", "upstream " + status);
        }
        return Map.of("status", "ok", "upstreamStatus", status);
    }

    private Map<String, Object> tokenRequest(LinkedMultiValueMap<String, String> form) {
        requireConfigured();
        String url = "https://" + props.mallId() + ".cafe24api.com/api/v2/oauth/token";
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (props.clientId() + ":" + props.clientSecret())
                        .getBytes(StandardCharsets.UTF_8));
        Map<String, Object> body;
        int status;
        try (var res = http.post().uri(url)
                .header("Authorization", basic)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .exchange((req, resp) -> resp, false)) {
            status = res.getStatusCode().value();
            body = status >= 200 && status < 300 ? res.bodyTo(Map.class) : null;
        } catch (java.io.IOException e) {
            throw new Cafe24OAuthException("TOKEN_EXCHANGE_FAILED", "I/O 실패");
        }
        if (status < 200 || status >= 300) {
            throw new Cafe24OAuthException("TOKEN_EXCHANGE_FAILED",
                    "upstream " + status);
        }
        if (body == null || body.get("access_token") == null
                || body.get("refresh_token") == null) {
            throw new Cafe24OAuthException("TOKEN_EXCHANGE_FAILED",
                    "응답에 access/refresh token 없음");
        }
        return body;
    }

    private void storeToken(Map<String, Object> t) {
        var c = cipher();
        jdbc.update("INSERT INTO cafe24_token"
                        + "(mall_id, access_token, refresh_token, scope,"
                        + " expires_at, refresh_token_expires_at, issued_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (mall_id) DO UPDATE SET "
                        + "access_token = EXCLUDED.access_token, "
                        + "refresh_token = EXCLUDED.refresh_token, "
                        + "scope = EXCLUDED.scope, "
                        + "expires_at = EXCLUDED.expires_at, "
                        + "refresh_token_expires_at = EXCLUDED.refresh_token_expires_at, "
                        + "issued_at = EXCLUDED.issued_at, updated_at = now()",
                props.mallId(),
                c.encrypt(String.valueOf(t.get("access_token"))),
                c.encrypt(String.valueOf(t.get("refresh_token"))),
                scopesText(t.get("scopes")),
                ts(t.get("expires_at")), ts(t.get("refresh_token_expires_at")),
                ts(t.get("issued_at")));
    }

    private Map<String, Object> currentToken() {
        var rows = jdbc.queryForList("SELECT * FROM cafe24_token WHERE mall_id = ?",
                props.mallId());
        if (rows.isEmpty()) {
            throw new Cafe24OAuthException("NOT_CONNECTED", "토큰 없음 — 설치 필요");
        }
        return rows.get(0);
    }

    private Cafe24TokenCipher cipher() {
        String material = props.tokenKey() != null && !props.tokenKey().isBlank()
                ? props.tokenKey()
                : props.clientSecret() + ":" + props.mallId();
        return new Cafe24TokenCipher(material);
    }

    private void requireConfigured() {
        if (props.mallId() == null || !MALL_ID.matcher(props.mallId()).matches()) {
            throw new Cafe24OAuthException("INVALID_MALL_ID",
                    "CAFE24_MALL_ID 형식 오류(소문자/숫자/하이픈)");
        }
        if (props.clientId() == null || props.clientId().isBlank()
                || props.clientSecret() == null || props.clientSecret().isBlank()) {
            throw new Cafe24OAuthException("NOT_CONFIGURED",
                    "CAFE24_* 환경변수 미설정");
        }
        if (props.redirectUri() == null
                || !props.redirectUri().startsWith("https://")) {
            throw new Cafe24OAuthException("HTTPS_REQUIRED",
                    "CAFE24_REDIRECT_URI는 https:// 여야 한다");
        }
    }

    private static String scopesText(Object scopes) {
        if (scopes instanceof List<?> list) {
            return String.join(",", list.stream().map(String::valueOf).toList());
        }
        return scopes == null ? null : String.valueOf(scopes);
    }

    private static java.sql.Timestamp ts(Object iso) {
        Instant i = toInstant(iso);
        return i == null ? null : java.sql.Timestamp.from(i);
    }

    private static Instant toInstant(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof java.sql.Timestamp ts) {
            return ts.toInstant();
        }
        String s = String.valueOf(v);
        try {
            return OffsetDateTime.parse(s).toInstant();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException ignored) {
        }
        try {
            // 카페24 문서의 "2021-03-01T14:00:00.000" 같은 오프셋 없는 형식 → KST
            return LocalDateTime.parse(s).toInstant(CAFE24_OFFSET);
        } catch (DateTimeParseException ignored) {
        }
        return null;
    }

    private static String enc(String v) {
        return URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8);
    }
}
