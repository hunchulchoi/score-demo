package com.wishket.scoredemo.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * M3-2: 원본·사본 버킷은 익명 접근이 거부된다 — private 버킷 속성을
 * 실제 MinIO 컨테이너로 고정한다. 앱이 익명 정책을 설정하지 않으므로
 * 생성된 버킷은 기본적으로 private이다.
 * (배포 환경 버킷 동일 검증은 scripts/verify.sh가 담당한다.)
 */
@Testcontainers(disabledWithoutDocker = true)
class AnonymousBucketAccessTest {

    @Container
    static GenericContainer<?> minio = new GenericContainer<>(
            DockerImageName.parse("quay.io/minio/minio:RELEASE.2025-09-07T16-13-09Z"))
            .withEnv("MINIO_ROOT_USER", "reg-key")
            .withEnv("MINIO_ROOT_PASSWORD", "reg-secret")
            .withCommand("server", "/data")
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000));

    static String endpoint;
    static S3Client s3;
    static final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void setUp() {
        endpoint = "http://" + minio.getHost() + ":" + minio.getMappedPort(9000);
        s3 = S3Client.builder().endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("reg-key", "reg-secret")))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(true).build())
                .build();
        // 앱이 쓰는 것과 같은 private 버킷 — 어떤 정책도 설정하지 않는다
        s3.createBucket(CreateBucketRequest.builder()
                .bucket("score-demo-originals").build());
        s3.createBucket(CreateBucketRequest.builder()
                .bucket("score-demo-copies").build());
        s3.putObject(PutObjectRequest.builder()
                        .bucket("score-demo-originals").key("originals/a.pdf").build(),
                RequestBody.fromBytes("%PDF-original".getBytes()));
        s3.putObject(PutObjectRequest.builder()
                        .bucket("score-demo-copies").key("copies/x.pdf").build(),
                RequestBody.fromBytes("%PDF-copy".getBytes()));
    }

    private static HttpResponse<String> anonGet(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(endpoint + path))
                        .timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void anonymousObjectGetIsDeniedOnBothBuckets() throws Exception {
        for (String path : List.of("/score-demo-originals/originals/a.pdf",
                "/score-demo-copies/copies/x.pdf")) {
            var res = anonGet(path);
            assertThat(res.statusCode()).as(path)
                    .isIn(403, 401); // MinIO AccessDenied
            assertThat(res.body()).contains("AccessDenied");
        }
    }

    @Test
    void anonymousBucketListIsDenied() throws Exception {
        for (String bucket : List.of("score-demo-originals", "score-demo-copies")) {
            var res = anonGet("/" + bucket + "/");
            assertThat(res.statusCode()).as(bucket).isIn(403, 401);
            assertThat(res.body()).contains("AccessDenied");
        }
    }

    @Test
    void anonymousPutIsDenied() throws Exception {
        var res = http.send(HttpRequest.newBuilder(
                        URI.create(endpoint + "/score-demo-copies/copies/evil.pdf"))
                        .timeout(Duration.ofSeconds(10))
                        .PUT(HttpRequest.BodyPublishers.ofString("%PDF-evil")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isIn(403, 401);
        assertThat(res.body()).contains("AccessDenied");
    }
}
