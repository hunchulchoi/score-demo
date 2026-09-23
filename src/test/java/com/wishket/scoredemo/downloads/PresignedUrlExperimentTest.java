package com.wishket.scoredemo.downloads;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.wishket.scoredemo.storage.PresignedUrlService;
import com.wishket.scoredemo.storage.StorageProperties;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * M2-4 선택 실험: 짧은 MinIO presigned URL의 재사용·만료·회수 불가 특성을
 * 실제 객체 스토리지로 측정한다. presigned URL은 API 권한 게이트를 우회하므로
 * 기본 다운로드 경로에는 사용하지 않는다 — 그 이유를 여기서 고정한다.
 */
@Testcontainers(disabledWithoutDocker = true)
class PresignedUrlExperimentTest {

    @Container
    static GenericContainer<?> minio = new GenericContainer<>(
            DockerImageName.parse("quay.io/minio/minio:RELEASE.2025-09-07T16-13-09Z"))
            .withEnv("MINIO_ROOT_USER", "exp-key")
            .withEnv("MINIO_ROOT_PASSWORD", "exp-secret")
            .withCommand("server", "/data")
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000));

    static String endpoint;
    static S3Client s3;
    static S3Presigner presigner;
    static PresignedUrlService service;
    static final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void setUp() {
        endpoint = "http://" + minio.getHost() + ":" + minio.getMappedPort(9000);
        var creds = StaticCredentialsProvider.create(
                AwsBasicCredentials.create("exp-key", "exp-secret"));
        var s3conf = S3Configuration.builder().pathStyleAccessEnabled(true).build();
        s3 = S3Client.builder().endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1).credentialsProvider(creds)
                .serviceConfiguration(s3conf).build();
        presigner = S3Presigner.builder().endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1).credentialsProvider(creds)
                .serviceConfiguration(s3conf).build();
        s3.createBucket(CreateBucketRequest.builder().bucket("copies").build());
        s3.putObject(PutObjectRequest.builder().bucket("copies").key("c/1.pdf").build(),
                RequestBody.fromBytes("%PDF-copy".getBytes()));
        service = new PresignedUrlService(presigner, new StorageProperties(
                endpoint, "us-east-1", "exp-key", "exp-secret",
                "originals", "copies", true));
    }

    private HttpResponse<byte[]> fetch(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void presignedUrlReusableUntilExpiry() throws Exception {
        var issued = service.presign("c/1.pdf", Duration.ofSeconds(60));

        assertThat(issued.url()).contains("X-Amz-Expires=60");
        assertThat(issued.expiresAt()).isAfter(java.time.Instant.now());

        // 만료 전 재사용 — 같은 URL로 반복 다운로드가 된다(횟수 제한 없음)
        assertThat(fetch(issued.url()).statusCode()).isEqualTo(200);
        var again = fetch(issued.url());
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(again.body()).isEqualTo("%PDF-copy".getBytes());
    }

    @Test
    void presignedUrlDeniesAfterExpiry() throws Exception {
        var issued = service.presign("c/exp.pdf", Duration.ofSeconds(1));
        s3.putObject(PutObjectRequest.builder().bucket("copies").key("c/exp.pdf").build(),
                RequestBody.fromBytes("x".getBytes()));

        assertThat(fetch(issued.url()).statusCode()).isEqualTo(200);

        // TTL 1s — 만료 확인은 최대 15s 폴링(시계/지연 플레이크 방지)
        HttpResponse<byte[]> res = null;
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            res = fetch(issued.url());
            if (res.statusCode() == 403) {
                break;
            }
            Thread.sleep(300);
        }
        assertThat(res.statusCode()).isEqualTo(403);
        assertThat(new String(res.body())).containsIgnoringCase("expired");
    }

    @Test
    void presignedUrlWorksIndependentOfServerState() throws Exception {
        // URL 발급 뒤 서버 측 상태(권한 회수·환불에 해당)가 어떻게 되든
        // URL은 자기완적 — presigner를 닫아도(=서버 상태와 무관) 만료 전까지
        // 그대로 동작한다. 환불 후 잔여 유효시간 노출의 근본 원인.
        // 별도 presigner로 발급 후 즉시 폐기 — 발급된 URL은 서명 수단과 무관
        var throwaway = S3Presigner.builder().endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("exp-key", "exp-secret")))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(true).build())
                .build();
        var issued = new PresignedUrlService(throwaway, new StorageProperties(
                endpoint, "us-east-1", "exp-key", "exp-secret",
                "originals", "copies", true))
                .presign("c/1.pdf", Duration.ofSeconds(60));
        throwaway.close();

        var res = fetch(issued.url());
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).isEqualTo("%PDF-copy".getBytes());
    }
}
