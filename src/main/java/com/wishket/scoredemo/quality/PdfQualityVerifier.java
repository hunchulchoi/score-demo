package com.wishket.scoredemo.quality;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Service;

import com.wishket.scoredemo.seed.SampleManifest.Entry;
import com.wishket.scoredemo.seed.SeedService;

/**
 * M1-3: 워터마크 사본의 품질·무결성 자동 검증.
 *
 * <p>검증 항목: 사본 열림, 권한 정책(복사·추출·수정 차단, 인쇄 허용),
 * 페이지 수/크기/회전 보존, 페이지별 traceId 텍스트,
 * 렌더 비교(푸터 밴드만 차이·본문 무차이). 실패는 예외가 아니라 결과의 failures에 모은다.
 * 시각적 가독성은 자동으로 판정하지 않는다 — 전/후 이미지의 사람 검수가 별도다.
 */
@Service
public class PdfQualityVerifier {

    private static final double FOOTER_FROM = 0.94;
    private static final double BODY_FROM = 0.40;
    private static final double BODY_TO = 0.80;
    private static final int MIN_FOOTER_DIFF = 50;
    private static final int STRONG_DIFF_THRESHOLD = 60;

    public record PageResult(int page, boolean ok, List<String> failures) {}

    public record SampleResult(String productId, String file, String anchor,
            boolean ok, List<String> failures, List<PageResult> pages,
            String originalSha256, String stampedSha256) {}

    public SampleResult verify(Entry entry, byte[] original, byte[] stamped,
            String traceId) {
        List<String> failures = new ArrayList<>();
        List<PageResult> pages = new ArrayList<>();
        String origSha = SeedService.sha256(original);
        String stampSha = SeedService.sha256(stamped);

        PDDocument origDoc;
        try {
            origDoc = Loader.loadPDF(original);
        } catch (IOException e) {
            return new SampleResult(entry.productId(), entry.file(),
                    entry.watermarkAnchor(), false,
                    List.of("원본 열림 실패: " + e.getMessage()), pages, origSha, stampSha);
        }
        PDDocument stampDoc;
        try {
            stampDoc = Loader.loadPDF(stamped);
        } catch (IOException e) {
            closeQuietly(origDoc);
            return new SampleResult(entry.productId(), entry.file(),
                    entry.watermarkAnchor(), false,
                    List.of("사본 열림 실패: " + e.getMessage()), pages, origSha, stampSha);
        }

        try (origDoc; stampDoc) {
            // 사본은 복사·추출·수정 차단 + 인쇄 허용의 권한 정책(암호화)이
            // 걸려 있어야 한다 — 없거나 허용 범위가 맞지 않으면 실패
            var ap = stampDoc.getCurrentAccessPermission();
            if (!stampDoc.isEncrypted() || ap.canExtractContent()
                    || ap.canExtractForAccessibility() || ap.canModify()
                    || ap.canModifyAnnotations() || ap.canFillInForm()
                    || ap.canAssembleDocument() || !ap.canPrint()
                    || !ap.canPrintFaithful()) {
                failures.add("사본 권한 정책 불일치(복사·추출·수정 차단, "
                        + "인쇄 허용이어야 함)");
            }
            if (!origSha.equals(entry.sha256())) {
                failures.add("원본 sha256 매니페스트 불일치");
            }
            if (origDoc.getNumberOfPages() != entry.pageCount()) {
                failures.add("원본 페이지 수 불일치: 매니페스트 " + entry.pageCount()
                        + " 실제 " + origDoc.getNumberOfPages());
            }
            if (stampDoc.getNumberOfPages() != origDoc.getNumberOfPages()) {
                failures.add("사본 페이지 수 불일치: 원본 " + origDoc.getNumberOfPages()
                        + " 사본 " + stampDoc.getNumberOfPages());
            }
            var origRenderer = new PDFRenderer(origDoc);
            var stampRenderer = new PDFRenderer(stampDoc);
            int n = Math.min(stampDoc.getNumberOfPages(),
                    Math.min(origDoc.getNumberOfPages(), entry.pageCount()));
            for (int i = 0; i < n; i++) {
                pages.add(checkPage(entry, origRenderer, stampRenderer,
                        origDoc, stampDoc, i, traceId));
            }
            pages.stream().filter(p -> !p.ok())
                    .forEach(p -> failures.add("p" + (p.page() + 1) + ": "
                            + String.join(", ", p.failures())));
        } catch (IOException e) {
            failures.add("검증 중 IO 오류: " + e.getMessage());
        }
        return new SampleResult(entry.productId(), entry.file(),
                entry.watermarkAnchor(), failures.isEmpty(), failures, pages,
                origSha, stampSha);
    }

    private PageResult checkPage(Entry entry, PDFRenderer origRenderer,
            PDFRenderer stampRenderer, PDDocument origDoc, PDDocument stampDoc,
            int i, String traceId) {
        List<String> pf = new ArrayList<>();
        var spec = entry.pages().get(i);
        var origPage = origDoc.getPage(i);
        var page = stampDoc.getPage(i);
        try {
            if (page.getRotation() != origPage.getRotation()
                    || page.getRotation() != spec.rotation()) {
                pf.add("회전 변경: 원본 " + origPage.getRotation()
                        + "→사본 " + page.getRotation());
            }
            var origBox = origPage.getMediaBox();
            if (page.getMediaBox().getWidth() != origBox.getWidth()
                    || page.getMediaBox().getHeight() != origBox.getHeight()
                    || page.getMediaBox().getWidth() != (float) spec.width()
                    || page.getMediaBox().getHeight() != (float) spec.height()) {
                pf.add("페이지 크기 변경");
            }
            if (!pageText(stampDoc, i).contains(traceId)) {
                pf.add("traceId 텍스트 없음");
            }
            BufferedImage before = origRenderer.renderImageWithDPI(i, 72);
            BufferedImage after = stampRenderer.renderImageWithDPI(i, 72);
            if (before.getWidth() != after.getWidth()
                    || before.getHeight() != after.getHeight()) {
                pf.add("렌더 크기 불일치");
            } else {
                if (diffPixels(before, after, FOOTER_FROM, 1.0) < MIN_FOOTER_DIFF) {
                    pf.add("푸터 워터마크 미검출");
                }
                // 본문에는 대형 워터마크가 의도적으로 찍힌다 — '희미하게'가
                // 요구라 강한 픽셀 변경이 없는지 검증한다
                if (strongDiffPixels(before, after, BODY_FROM, BODY_TO,
                        STRONG_DIFF_THRESHOLD) > 0) {
                    pf.add("본문 강한 픽셀 변경");
                }
            }
        } catch (IOException | RuntimeException e) {
            pf.add("페이지 검증 오류: " + e.getMessage());
        }
        return new PageResult(i, pf.isEmpty(), pf);
    }

    private static String pageText(PDDocument doc, int pageIndex) throws IOException {
        var stripper = new PDFTextStripper();
        stripper.setStartPage(pageIndex + 1);
        stripper.setEndPage(pageIndex + 1);
        return stripper.getText(doc);
    }

    /** 채널 평균 diff가 threshold 이상으로 바뀐 픽셀 수 — 희미한 워터마크는 0 */
    private static int strongDiffPixels(BufferedImage a, BufferedImage b,
            double yFrom, double yTo, int threshold) {
        int diff = 0;
        for (int y = (int) (a.getHeight() * yFrom); y < (int) (a.getHeight() * yTo); y++) {
            for (int x = 0; x < a.getWidth(); x++) {
                int ca = a.getRGB(x, y);
                int cb = b.getRGB(x, y);
                int lum = (Math.abs((ca >> 16 & 0xff) - (cb >> 16 & 0xff))
                        + Math.abs((ca >> 8 & 0xff) - (cb >> 8 & 0xff))
                        + Math.abs((ca & 0xff) - (cb & 0xff))) / 3;
                if (lum >= threshold) {
                    diff++;
                }
            }
        }
        return diff;
    }

    private static int diffPixels(BufferedImage a, BufferedImage b,
            double yFrom, double yTo) {
        if (a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight()) {
            return Integer.MAX_VALUE;
        }
        int diff = 0;
        for (int y = (int) (a.getHeight() * yFrom); y < (int) (a.getHeight() * yTo); y++) {
            for (int x = 0; x < a.getWidth(); x++) {
                if (a.getRGB(x, y) != b.getRGB(x, y)) {
                    diff++;
                }
            }
        }
        return diff;
    }

    private static void closeQuietly(PDDocument doc) {
        try {
            doc.close();
        } catch (IOException ignored) { }
    }
}
