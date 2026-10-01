package com.wishket.scoredemo.quality;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import com.wishket.scoredemo.seed.SampleManifest;
import com.wishket.scoredemo.seed.SampleManifest.Entry;
import com.wishket.scoredemo.watermark.CopyProtection;
import com.wishket.scoredemo.watermark.WatermarkService;

/**
 * M1-3: 워터마크 전후 품질·무결성 자동 검증 + 샘플 보고서.
 * 손상·누락·회전·이미지 PDF를 실패로 처리하고 전/후 이미지+판정표를 생성한다.
 */
class PdfQualityVerifierTest {

    private static final LocalDate PURCHASED = LocalDate.of(2026, 9, 23);
    private static final String TRACE = "TRC-QA-0001";

    private final PdfQualityVerifier verifier = new PdfQualityVerifier();
    private final WatermarkService watermark = new WatermarkService();

    static Stream<Entry> samples() {
        return SampleManifest.load().entries().stream();
    }

    private static byte[] read(String file) {
        try {
            return new PathMatchingResourcePatternResolver()
                    .getResource("classpath:samples/" + file).getInputStream().readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static WatermarkService.Anchor anchorOf(Entry e) {
        return "footer-right".equals(e.watermarkAnchor())
                ? WatermarkService.Anchor.FOOTER_RIGHT
                : WatermarkService.Anchor.FOOTER_CENTER;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    void validWatermarkPassesAllChecks(Entry entry) throws IOException {
        byte[] original = read(entry.file());
        byte[] stamped = watermark.apply(original, TRACE, PURCHASED, anchorOf(entry));

        PdfQualityVerifier.SampleResult result =
                verifier.verify(entry, original, stamped, TRACE);

        assertThat(result.ok()).as("%s: %s", entry.file(), result.failures()).isTrue();
        assertThat(result.failures()).isEmpty();
        assertThat(result.pages()).hasSize(entry.pageCount());
        assertThat(result.originalSha256()).isNotBlank();
        assertThat(result.stampedSha256()).isNotEqualTo(result.originalSha256());
    }

    @Test
    void truncatedPdfFailsWithoutThrowing() throws IOException {
        Entry entry = SampleManifest.load().entries().get(0);
        byte[] original = read(entry.file());
        byte[] stamped = watermark.apply(original, TRACE, PURCHASED);
        byte[] truncated = new byte[stamped.length / 2];
        System.arraycopy(stamped, 0, truncated, 0, truncated.length);

        PdfQualityVerifier.SampleResult result =
                verifier.verify(entry, original, truncated, TRACE);

        assertThat(result.ok()).isFalse();
        assertThat(result.failures()).isNotEmpty();
    }

    @Test
    void missingWatermarkFails() {
        Entry entry = SampleManifest.load().entries().get(0);
        byte[] original = read(entry.file());

        // "사본"이 원본 그대로 — 워터마크 없음
        PdfQualityVerifier.SampleResult result =
                verifier.verify(entry, original, original, TRACE);

        assertThat(result.ok()).isFalse();
        assertThat(String.join("\n", result.failures())).contains("traceId");
    }

    @Test
    void droppedPageFails() throws IOException {
        Entry entry = SampleManifest.load().entries().stream()
                .filter(e -> e.pageCount() > 1).findFirst().orElseThrow();
        byte[] original = read(entry.file());
        byte[] stamped = watermark.apply(original, TRACE, PURCHASED, anchorOf(entry));

        // 마지막 페이지를 제거한 손상 사본
        byte[] broken;
        try (PDDocument doc = Loader.loadPDF(stamped)) {
            doc.removePage(doc.getNumberOfPages() - 1);
            CopyProtection.apply(doc); // 변조 후에도 권한 정책은 유지
            var baos = new java.io.ByteArrayOutputStream();
            doc.save(baos);
            broken = baos.toByteArray();
        }

        PdfQualityVerifier.SampleResult result =
                verifier.verify(entry, original, broken, TRACE);

        assertThat(result.ok()).isFalse();
        assertThat(String.join("\n", result.failures())).contains("페이지");
    }

    @Test
    void wrongTraceIdFails() throws IOException {
        Entry entry = SampleManifest.load().entries().get(0);
        byte[] original = read(entry.file());
        byte[] stamped = watermark.apply(original, "TRC-OTHER-9999", PURCHASED);

        PdfQualityVerifier.SampleResult result =
                verifier.verify(entry, original, stamped, TRACE);

        assertThat(result.ok()).isFalse();
    }

    @Test
    void unprotectedCopyFailsPermissionCheck() throws IOException {
        Entry entry = SampleManifest.load().entries().get(0);
        byte[] original = read(entry.file());
        byte[] stamped = watermark.apply(original, TRACE, PURCHASED, anchorOf(entry));

        // 권한 정책을 벗긴 사본 — 추출·수정 차단이 없으면 검증 실패여야 한다
        byte[] unprotected;
        try (PDDocument doc = Loader.loadPDF(stamped)) {
            doc.setAllSecurityToBeRemoved(true);
            var baos = new java.io.ByteArrayOutputStream();
            doc.save(baos);
            unprotected = baos.toByteArray();
        }

        var result = verifier.verify(entry, original, unprotected, TRACE);
        assertThat(result.ok()).isFalse();
        assertThat(String.join("\n", result.failures())).contains("권한");
    }

    @Test
    void copyAllowingFormFillFailsPermissionCheck() throws IOException {
        Entry entry = SampleManifest.load().entries().get(0);
        byte[] original = read(entry.file());
        byte[] stamped = watermark.apply(original, TRACE, PURCHASED, anchorOf(entry));

        // 추출·수정은 차단하지만 폼 입력이 허용된 불완전 정책의 사본
        byte[] lax;
        try (PDDocument doc = Loader.loadPDF(stamped)) {
            var perms = new org.apache.pdfbox.pdmodel.encryption.AccessPermission();
            perms.setCanPrint(true);
            perms.setCanPrintFaithful(true);
            perms.setCanExtractContent(false);
            perms.setCanExtractForAccessibility(false);
            perms.setCanModify(false);
            perms.setCanModifyAnnotations(false);
            perms.setCanAssembleDocument(false);
            perms.setCanFillInForm(true); // 허용되어서는 안 되는 플래그
            var policy = new org.apache.pdfbox.pdmodel.encryption
                    .StandardProtectionPolicy("o", "", perms);
            policy.setEncryptionKeyLength(256);
            policy.setPreferAES(true);
            doc.protect(policy);
            var baos = new java.io.ByteArrayOutputStream();
            doc.save(baos);
            lax = baos.toByteArray();
        }

        var result = verifier.verify(entry, original, lax, TRACE);
        assertThat(result.ok()).isFalse();
        assertThat(String.join("\n", result.failures())).contains("권한");
    }

    @Test
    void corruptedOriginalFailsSoftly() throws IOException {
        Entry entry = SampleManifest.load().entries().get(0);
        byte[] original = read(entry.file());
        byte[] truncated = new byte[original.length / 2];
        System.arraycopy(original, 0, truncated, 0, truncated.length);

        PdfQualityVerifier.SampleResult result =
                verifier.verify(entry, truncated, truncated, TRACE);

        assertThat(result.ok()).isFalse();
        assertThat(result.failures()).isNotEmpty();
    }

    @Test
    void manifestShaMismatchFails() throws IOException {
        Entry entry = SampleManifest.load().entries().get(0);
        Entry tampered = new Entry(entry.productId(), entry.file(), entry.objectKey(),
                entry.version(), "0".repeat(64), entry.pageCount(), entry.pages(),
                entry.watermarkAnchor(), entry.description());
        byte[] original = read(entry.file());
        byte[] stamped = watermark.apply(original, TRACE, PURCHASED);

        PdfQualityVerifier.SampleResult result =
                verifier.verify(tampered, original, stamped, TRACE);

        assertThat(result.ok()).isFalse();
        assertThat(String.join("\n", result.failures())).contains("sha256");
    }

    @Test
    void rotationChangedFails() throws IOException {
        Entry entry = SampleManifest.load().entries().get(0);
        byte[] original = read(entry.file());
        byte[] stamped = watermark.apply(original, TRACE, PURCHASED);

        byte[] tampered;
        try (PDDocument doc = Loader.loadPDF(stamped)) {
            doc.getPage(0).setRotation(90);
            CopyProtection.apply(doc); // 변조 후에도 권한 정책은 유지
            var baos = new java.io.ByteArrayOutputStream();
            doc.save(baos);
            tampered = baos.toByteArray();
        }

        PdfQualityVerifier.SampleResult result =
                verifier.verify(entry, original, tampered, TRACE);

        assertThat(result.ok()).isFalse();
        assertThat(String.join("\n", result.failures())).contains("회전");
    }

    @Test
    void bodyPixelChangeFails() throws IOException {
        Entry entry = SampleManifest.load().entries().get(0);
        byte[] original = read(entry.file());
        byte[] stamped = watermark.apply(original, TRACE, PURCHASED);

        // 본문 영역에 사각형을 덧그린 변조 사본
        byte[] tampered;
        try (PDDocument doc = Loader.loadPDF(stamped)) {
            var page = doc.getPage(0);
            try (var cs = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page,
                    org.apache.pdfbox.pdmodel.PDPageContentStream.AppendMode.APPEND,
                    true, true)) {
                cs.setNonStrokingColor(0f, 0f, 0f);
                float h = page.getMediaBox().getHeight();
                cs.addRect(100, h * 0.5f, 200, 60);
                cs.fill();
            }
            CopyProtection.apply(doc); // 변조 후에도 권한 정책은 유지
            var baos = new java.io.ByteArrayOutputStream();
            doc.save(baos);
            tampered = baos.toByteArray();
        }

        PdfQualityVerifier.SampleResult result =
                verifier.verify(entry, original, tampered, TRACE);

        assertThat(result.ok()).isFalse();
        assertThat(String.join("\n", result.failures())).contains("본문");
    }

    @Test
    void missingSampleBecomesFailRowNotAbort(@TempDir Path out) throws IOException {
        var generator = new QualityReportGenerator(watermark, verifier);
        var entries = SampleManifest.load().entries();
        var ghost = new Entry("prod-ghost", "no-such-file.pdf", "originals/x.pdf",
                1, "0".repeat(64), 1, List.of(
                        new SampleManifest.PageSpec(595, 842, 0)),
                "footer-center", "존재하지 않는 파일");
        var mixed = new ArrayList<>(List.of(ghost));
        mixed.addAll(entries.subList(0, 2));

        generator.generate(out, mixed);

        String json = Files.readString(out.resolve("report.json"));
        assertThat(json).contains("prod-ghost").contains("처리 실패");
        String md = Files.readString(out.resolve("report.md"));
        assertThat(md).contains("prod-ghost").contains("FAIL")
                .contains("prod-score-001");
    }

    @Test
    void reportArtifactsAreGenerated() throws IOException {
        // 검수 산출물은 매 테스트 실행 때마다 재생성된다
        Path out = Path.of("build/reports/quality");
        var generator = new QualityReportGenerator(watermark, verifier);

        Path report = generator.generate(out);

        assertThat(report).exists();
        assertThat(Files.exists(out.resolve("report.json"))).isTrue();
        assertThat(Files.exists(out.resolve("report.md"))).isTrue();
        // 샘플별 전/후 이미지
        Entry first = SampleManifest.load().entries().get(0);
        assertThat(Files.exists(out.resolve(first.productId() + "-p1-before.png"))).isTrue();
        assertThat(Files.exists(out.resolve(first.productId() + "-p1-after.png"))).isTrue();
        String md = Files.readString(out.resolve("report.md"));
        assertThat(md).contains("prod-score-001");
        assertThat(md).contains("가독성"); // 사람 검수 필요 안내
    }
}
