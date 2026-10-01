package com.wishket.scoredemo.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeAll;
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
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.wishket.scoredemo.copies.CopyService;
import com.wishket.scoredemo.seed.SeedService;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * M3-3: 정상·환불·예외 시연 E2E — HTTP 레벨에서 시드→승인→개인화 다운로드→
 * 추적 ID 상이→횟수 초과/만료/타인 차단→환불 차단→관리자 감사 로그까지
 * 한 흐름으로 관통한다. 사본 생성은 mock 없이 실 MinIO/PDFBox를 거친다.
 * 다운로드된 PDF와 단계별 응답은 build/evidence/m3-3/에 남긴다.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
class E2EDemoFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> pg =
            new PostgreSQLContainer<>("postgres:17-alpine");

    @Container
    static GenericContainer<?> minio = new GenericContainer<>(
            DockerImageName.parse("quay.io/minio/minio:RELEASE.2025-09-07T16-13-09Z"))
            .withEnv("MINIO_ROOT_USER", "e2e-key")
            .withEnv("MINIO_ROOT_PASSWORD", "e2e-secret")
            .withCommand("server", "/data")
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000));

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry r) {
        r.add("score.storage.endpoint", () ->
                "http://" + minio.getHost() + ":" + minio.getMappedPort(9000));
        r.add("score.storage.access-key", () -> "e2e-key");
        r.add("score.storage.secret-key", () -> "e2e-secret");
        r.add("score.storage.region", () -> "us-east-1");
        r.add("score.storage.force-path-style", () -> "true");
    }

    @org.springframework.boot.test.web.server.LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    static final Path EVIDENCE = Path.of("build/evidence/m3-3");

    static S3Client s3;
    static Map<String, byte[]> originals;

    long orderA;      // buyer-a pending → 승인 대상
    long itemA;
    long orderB;      // buyer-b pending → 승인 대상
    long itemB;
    long orderExpired; // buyer-a paid + 만료 entitlement
    long itemExpired;

    @BeforeAll
    static void seedStorage() throws Exception {
        s3 = S3Client.builder()
                .endpointOverride(URI.create("http://" + minio.getHost()
                        + ":" + minio.getMappedPort(9000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("e2e-key", "e2e-secret")))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(true).build())
                .build();
        s3.createBucket(CreateBucketRequest.builder()
                .bucket("score-demo-originals").build());
        s3.createBucket(CreateBucketRequest.builder()
                .bucket("score-demo-copies").build());
        var loader = new org.springframework.core.io.DefaultResourceLoader();
        originals = Map.of(
                "prod-score-001", read(loader, "samples/etude-single.pdf"),
                "prod-score-002", read(loader, "samples/sonata-multi.pdf"),
                "prod-score-003", read(loader, "samples/march-landscape.pdf"));
        for (var e : originals.entrySet()) {
            s3.putObject(PutObjectRequest.builder()
                            .bucket("score-demo-originals")
                            .key("originals/" + e.getKey() + ".pdf").build(),
                    RequestBody.fromBytes(e.getValue()));
        }
        Files.createDirectories(EVIDENCE);
    }

    private static byte[] read(
            org.springframework.core.io.ResourceLoader loader, String path)
            throws Exception {
        return loader.getResource("classpath:" + path).getInputStream()
                .readAllBytes();
    }

    @BeforeEach
    void seedDb() {
        jdbc.update("DELETE FROM download_attempt");
        jdbc.update("DELETE FROM copy_attempt");
        jdbc.update("DELETE FROM entitlement");
        jdbc.update("DELETE FROM watermarked_copy");
        jdbc.update("DELETE FROM order_item");
        jdbc.update("DELETE FROM orders");
        jdbc.update("DELETE FROM asset");
        jdbc.update("DELETE FROM processed_event");
        for (var e : originals.entrySet()) {
            jdbc.update("INSERT INTO asset(product_id, original_key, version, "
                            + "checksum) VALUES (?, ?, 1, ?)",
                    e.getKey(), "originals/" + e.getKey() + ".pdf",
                    SeedService.sha256(e.getValue()));
        }
        orderA = insertOrder("buyer-a", "pending");
        itemA = insertItem(orderA, "prod-score-001");
        orderB = insertOrder("buyer-b", "pending");
        itemB = insertItem(orderB, "prod-score-003");
        orderExpired = insertOrder("buyer-a", "paid");
        itemExpired = insertItem(orderExpired, "prod-score-002");
        jdbc.update("INSERT INTO entitlement(order_item_id, status, expires_at, "
                        + "max_downloads, download_count) VALUES (?, 'active', "
                        + "?, 5, 0)", itemExpired,
                java.sql.Timestamp.from(
                        java.time.Instant.now().minusSeconds(3600)));
    }

    private long insertOrder(String buyer, String status) {
        return jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES (?, ?) RETURNING id",
                Long.class, buyer, status);
    }

    private long insertItem(long orderId, String productId) {
        return jdbc.queryForObject(
                "INSERT INTO order_item(order_id, product_id) VALUES (?, ?) "
                        + "RETURNING id", Long.class, orderId, productId);
    }

    private TestRestTemplate rest() {
        return new TestRestTemplate();
    }

    private String login(String user, String pw) {
        var res = rest().postForEntity("http://localhost:" + port
                        + "/api/auth/login",
                Map.of("username", user, "password", pw), String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        var setCookie = res.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).as("로그인 응답에 세션 쿠키").isNotNull()
                .isNotEmpty();
        String cookie = setCookie.get(0);
        assertThat(cookie).contains("HttpOnly").contains("SameSite=Strict");
        return cookie.split(";")[0];
    }

    /** 주문 상세 본문에서 특정 항목의 entitlement 맵을 꺼낸다. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> entitlementOf(Map<String, Object> detail,
                                                     long itemId) {
        var items = (List<Map<String, Object>>) detail.get("items");
        var item = items.stream()
                .filter(i -> ((Number) i.get("id")).longValue() == itemId)
                .findFirst().orElseThrow(() -> new AssertionError(
                        "주문 상세에 item " + itemId + " 없음: " + items));
        return (Map<String, Object>) item.get("entitlement");
    }

    private <T> ResponseEntity<T> req(HttpMethod m, String path, String cookie,
                                      Object body, Class<T> type) {
        var h = new HttpHeaders();
        if (cookie != null) {
            h.add(HttpHeaders.COOKIE, cookie);
        }
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest().exchange("http://localhost:" + port + path, m,
                new HttpEntity<>(body, h), type);
    }

    private void writeEvidence(String name, byte[] body) throws Exception {
        Files.write(EVIDENCE.resolve(name), body);
    }

    @Test
    void fullDemoFlow() throws Exception {
        var transcript = new StringBuilder();
        var step = new Object() {
            void log(String s) {
                transcript.append(s).append('\n');
                System.out.println("[E2E] " + s);
            }
        };

        // [0] 미인증 접근 — 표면 전체 401
        assertThat(req(HttpMethod.GET, "/api/orders", null, null, String.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        step.log("0 미인증 /api/orders → 401");

        String buyerA = login("buyer-a", "buyer-a-demo-pw");
        String buyerB = login("buyer-b", "buyer-b-demo-pw");
        String operator = login("operator", "operator-demo-pw");
        step.log("1 로그인 buyer-a/buyer-b/operator → 200 + HttpOnly 세션");

        // [2] 승인 전 — 결제 대기 주문은 다운로드 거부
        var beforeApprove = req(HttpMethod.GET, "/api/orders/" + orderA
                + "/items/" + itemA + "/download", buyerA, null, String.class);
        assertThat(beforeApprove.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(beforeApprove.getBody()).contains("ORDER_NOT_PAID");
        step.log("2 승인 전 다운로드 → 403 ORDER_NOT_PAID");

        // [3] 운영자 결제 확정 이벤트 → 주문 paid + entitlement 생성
        var approve = req(HttpMethod.POST, "/api/admin/events", operator,
                Map.of("eventId", "e2e-approve-a", "type", "payment.approved",
                        "orderId", orderA), Map.class);
        assertThat(approve.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(approve.getBody()).containsEntry("result", "applied")
                .containsEntry("orderStatus", "paid");
        step.log("3 payment.approved → 주문 " + orderA + " paid, entitlement 생성");

        // [4] 구매자A 주문 상세 — paid/active/남은횟수
        var detail = req(HttpMethod.GET, "/api/orders/" + orderA, buyerA, null,
                Map.class);
        assertThat(detail.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(detail.getBody()).containsEntry("status", "paid");
        var ent = entitlementOf(detail.getBody(), itemA);
        assertThat(ent).containsEntry("status", "active")
                .containsEntry("remainingDownloads", 5);
        step.log("4 주문 상세 → paid, entitlement active, 남은 5/5");

        // [5] 개인화 PDF 다운로드 — 실 MinIO 원본 → 워터마크 → 스트리밍
        var dlA = req(HttpMethod.GET, "/api/orders/" + orderA + "/items/"
                + itemA + "/download", buyerA, null, byte[].class);
        assertThat(dlA.getStatusCode()).isEqualTo(HttpStatus.OK);
        byte[] pdfA = dlA.getBody();
        assertThat(pdfA).isNotNull();
        assertThat(new String(pdfA, 0, 5, StandardCharsets.US_ASCII))
                .isEqualTo("%PDF-");
        assertThat(dlA.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
                .contains("filename*=UTF-8''")
                .contains(CopyService.traceIdFor(itemA));
        String textA;
        try (var doc = Loader.loadPDF(pdfA)) {
            textA = new PDFTextStripper().getText(doc);
        }
        String traceA = CopyService.traceIdFor(itemA);
        assertThat(textA).contains(traceA);
        writeEvidence("buyerA-order" + orderA + "-item" + itemA + ".pdf", pdfA);
        step.log("5 다운로드 → 200, PDF에 추적 ID " + traceA + " 확인");

        // [6] 다운로드 카운트 차감 확인
        var after1 = req(HttpMethod.GET, "/api/orders/" + orderA, buyerA, null,
                Map.class);
        assertThat(after1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(entitlementOf(after1.getBody(), itemA))
                .containsEntry("remainingDownloads", 4)
                .containsEntry("downloadCount", 1);
        step.log("6 카운트 차감 → 남은 4/5");

        // [7] 구매자B 승인·다운로드 — 다른 추적 ID
        var approveB = req(HttpMethod.POST, "/api/admin/events", operator,
                Map.of("eventId", "e2e-approve-b", "type", "payment.approved",
                        "orderId", orderB), Map.class);
        assertThat(approveB.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(approveB.getBody()).containsEntry("result", "applied")
                .containsEntry("orderStatus", "paid");
        var dlB = req(HttpMethod.GET, "/api/orders/" + orderB + "/items/"
                + itemB + "/download", buyerB, null, byte[].class);
        assertThat(dlB.getStatusCode()).isEqualTo(HttpStatus.OK);
        String textB;
        try (var doc = Loader.loadPDF(dlB.getBody())) {
            textB = new PDFTextStripper().getText(doc);
        }
        String traceB = CopyService.traceIdFor(itemB);
        assertThat(textB).contains(traceB);
        assertThat(traceB).isNotEqualTo(traceA);
        writeEvidence("buyerB-order" + orderB + "-item" + itemB + ".pdf",
                dlB.getBody());
        step.log("7 구매자B 다운로드 → 추적 ID " + traceB + " (A와 상이)");

        // [8] IDOR — A가 B의 항목을 다운로드 시도 → 404
        var idor = req(HttpMethod.GET, "/api/orders/" + orderB + "/items/"
                + itemB + "/download", buyerA, null, String.class);
        assertThat(idor.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        step.log("8 IDOR A→B 다운로드 → 404");

        // [9] 횟수 초과 — 남은 4회를 모두 소비하면 다음 요청은 거부
        for (int i = 0; i < 4; i++) {
            var dl = req(HttpMethod.GET, "/api/orders/" + orderA + "/items/"
                    + itemA + "/download", buyerA, null, byte[].class);
            assertThat(dl.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        var over = req(HttpMethod.GET, "/api/orders/" + orderA + "/items/"
                + itemA + "/download", buyerA, null, String.class);
        assertThat(over.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(over.getBody()).contains("ENTITLEMENT_EXHAUSTED");
        step.log("9 5회 소진 후 추가 요청 → 403 ENTITLEMENT_EXHAUSTED");

        // [10] 만료 entitlement — active지만 expires_at 경과 → 거부
        var expired = req(HttpMethod.GET, "/api/orders/" + orderExpired
                + "/items/" + itemExpired + "/download", buyerA, null,
                String.class);
        assertThat(expired.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(expired.getBody()).contains("ENTITLEMENT_EXPIRED");
        step.log("10 만료 entitlement 다운로드 → 403 ENTITLEMENT_EXPIRED");

        // [11] 환불 이벤트 → 다음 요청부터 즉시 차단
        var cancel = req(HttpMethod.POST, "/api/admin/events", operator,
                Map.of("eventId", "e2e-refund-a", "type", "payment.cancelled",
                        "orderId", orderA), Map.class);
        assertThat(cancel.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(cancel.getBody()).containsEntry("result", "applied")
                .containsEntry("orderStatus", "refunded");
        var afterRefund = req(HttpMethod.GET, "/api/orders/" + orderA
                + "/items/" + itemA + "/download", buyerA, null, String.class);
        assertThat(afterRefund.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(afterRefund.getBody()).contains("ORDER_NOT_PAID");
        step.log("11 payment.cancelled → refunded, 재요청 → 403 ORDER_NOT_PAID");

        // [12] 운영자 감사 로그 — 다운로드 시도(허용 5 + 거부 ≥3)·사본 시도·
        //        ready 상태가 기록되고 객체 키는 응답에 없다
        var admin = req(HttpMethod.GET, "/api/admin/orders/" + orderA, operator,
                null, Map.class);
        assertThat(admin.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        var adminItems = (List<Map<String, Object>>)
                admin.getBody().get("items");
        var adminItem = adminItems.stream()
                .filter(i -> ((Number) i.get("id")).longValue() == itemA)
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        var attempts = (List<Map<String, Object>>) adminItem.get("attempts");
        long allowed = attempts.stream()
                .filter(a -> "allowed".equals(a.get("decision"))).count();
        long denied = attempts.stream()
                .filter(a -> "denied".equals(a.get("decision"))).count();
        // 허용 5회(1+4), 거부 = 소진 후 + 환불 후 = 2회.
        // 승인 전 거부는 entitlement가 없어 download_attempt에 기록되지 않는다.
        assertThat(allowed).as("allowed 시도").isEqualTo(5);
        assertThat(denied).as("denied 시도").isEqualTo(2);
        @SuppressWarnings("unchecked")
        var copy = (Map<String, Object>) adminItem.get("copy");
        assertThat(copy).as("사본 메타").containsEntry("status", "ready");
        String adminBody = String.valueOf(admin.getBody());
        assertThat(adminBody).contains("copyAttempts")
                .doesNotContain("copies/").doesNotContain("originals/");
        writeEvidence("admin-order-" + orderA + ".json",
                adminBody.getBytes(StandardCharsets.UTF_8));
        step.log("12 운영자 상세 → allowed=" + allowed + " denied=" + denied
                + ", 사본 ready, 객체 키 미노출");

        writeEvidence("transcript.txt",
                transcript.toString().getBytes(StandardCharsets.UTF_8));
    }
}
