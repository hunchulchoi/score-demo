package com.wishket.scoredemo.quality;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import javax.imageio.ImageIO;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import com.wishket.scoredemo.quality.PdfQualityVerifier.SampleResult;
import com.wishket.scoredemo.seed.SampleManifest;
import com.wishket.scoredemo.seed.SampleManifest.Entry;
import com.wishket.scoredemo.watermark.WatermarkService;

import tools.jackson.databind.ObjectMapper;

/**
 * M1-3: 샘플 전종에 대해 워터마크 사본을 만들고 검증한 뒤,
 * 사람이 검수할 수 있는 전/후 PNG와 판정표(report.md/report.json)를 생성한다.
 */
public class QualityReportGenerator {

    private static final LocalDate PURCHASED = LocalDate.of(2026, 9, 23);

    private final WatermarkService watermark;
    private final PdfQualityVerifier verifier;

    public QualityReportGenerator(WatermarkService watermark,
            PdfQualityVerifier verifier) {
        this.watermark = watermark;
        this.verifier = verifier;
    }

    public Path generate(Path outDir) throws IOException {
        return generate(outDir, SampleManifest.load().entries());
    }

    public Path generate(Path outDir, List<Entry> entries) throws IOException {
        Files.createDirectories(outDir);
        List<SampleResult> results = new ArrayList<>();
        for (Entry e : entries) {
            // 샘플 하나의 실패가 전체 보고서를 중단시키지 않는다 — FAIL 행으로 기록
            try {
                byte[] original = read(e.file());
                String traceId = "TRC-QA-" + e.productId();
                byte[] stamped = watermark.apply(original, traceId, PURCHASED,
                        anchorOf(e));
                SampleResult result = verifier.verify(e, original, stamped, traceId);
                results.add(result);
                writePageImages(outDir, e, original, stamped);
            } catch (Exception ex) {
                results.add(new SampleResult(e.productId(), e.file(),
                        e.watermarkAnchor(), false,
                        List.of("처리 실패: " + ex.getMessage()), List.of(), "", ""));
            }
        }
        writeJson(outDir, results);
        writeMarkdown(outDir, results);
        return outDir;
    }

    private void writePageImages(Path outDir, Entry e, byte[] original, byte[] stamped)
            throws IOException {
        try (PDDocument o = Loader.loadPDF(original);
                PDDocument s = Loader.loadPDF(stamped)) {
            var or = new PDFRenderer(o);
            var sr = new PDFRenderer(s);
            for (int i = 0; i < e.pageCount(); i++) {
                ImageIO.write(or.renderImageWithDPI(i, 96), "png",
                        outDir.resolve(e.productId() + "-p" + (i + 1) + "-before.png")
                                .toFile());
                ImageIO.write(sr.renderImageWithDPI(i, 96), "png",
                        outDir.resolve(e.productId() + "-p" + (i + 1) + "-after.png")
                                .toFile());
            }
        }
    }

    private void writeJson(Path outDir, List<SampleResult> results) throws IOException {
        new ObjectMapper().writerWithDefaultPrettyPrinter()
                .writeValue(outDir.resolve("report.json").toFile(), results);
    }

    private void writeMarkdown(Path outDir, List<SampleResult> results)
            throws IOException {
        var sb = new StringBuilder();
        sb.append("# M1-3 워터마크 품질 보고서\n\n");
        sb.append("자동 점검은 열림·페이지 수·크기/회전·traceId·렌더 픽셀 차이만 검증한다. ");
        sb.append("**시각적 가독성은 100% 보증하지 않는다** — 샘플별 전/후 이미지를 사람이 확인할 것.\n\n");
        sb.append("| 샘플 | 파일 | 원본 sha256 | 페이지 | 판정 | 실패 사유 | 이미지 |\n");
        sb.append("|---|---|---|---|---|---|---|\n");
        for (SampleResult r : results) {
            String imgs = r.pages().isEmpty() ? "-"
                    : r.pages().stream()
                            .map(p -> "p" + (p.page() + 1) + " [전]("
                                    + r.productId() + "-p" + (p.page() + 1)
                                    + "-before.png) [후](" + r.productId()
                                    + "-p" + (p.page() + 1) + "-after.png)")
                            .collect(java.util.stream.Collectors.joining("<br>"));
            String shortSha = r.originalSha256() == null
                    || r.originalSha256().length() < 12
                    ? "-" : r.originalSha256().substring(0, 12);
            sb.append("| ").append(r.productId())
                    .append(" | ").append(r.file())
                    .append(" | ").append(shortSha)
                    .append(" | ").append(r.pages().size())
                    .append(" | ").append(r.ok() ? "PASS" : "FAIL")
                    .append(" | ").append(r.failures().isEmpty()
                            ? "-" : String.join("; ", r.failures()))
                    .append(" | ").append(imgs)
                    .append(" |\n");
        }
        Files.writeString(outDir.resolve("report.md"), sb.toString());
    }

    private static WatermarkService.Anchor anchorOf(Entry e) {
        return "footer-right".equals(e.watermarkAnchor())
                ? WatermarkService.Anchor.FOOTER_RIGHT
                : WatermarkService.Anchor.FOOTER_CENTER;
    }

    private static byte[] read(String file) {
        try {
            return new PathMatchingResourcePatternResolver()
                    .getResource("classpath:samples/" + file).getInputStream().readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
