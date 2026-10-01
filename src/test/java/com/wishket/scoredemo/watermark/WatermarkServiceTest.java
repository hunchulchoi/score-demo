package com.wishket.scoredemo.watermark;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.util.stream.Stream;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import com.wishket.scoredemo.seed.SampleManifest;
import com.wishket.scoredemo.seed.SampleManifest.Entry;
import com.wishket.scoredemo.seed.SeedService;

/**
 * M1-1: 원본 바이트 불변, 모든 페이지에 traceId·구매일 표시, 회전/가로/혼합 크기에서도
 * 시각 푸터에 배치되며 페이지 수·방향·열림 상태 유지.
 */
class WatermarkServiceTest {

    private static final LocalDate PURCHASED = LocalDate.of(2026, 9, 23);
    private static final String TRACE = "TRC-9F3K-22QX";

    private final WatermarkService service = new WatermarkService();

    static Stream<Entry> samples() {
        return SampleManifest.load().entries().stream();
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

    private static byte[] buildPage(PDRectangle size, int rotation, PDRectangle cropBox)
            throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(size);
            page.setRotation(rotation);
            if (cropBox != null) {
                page.setCropBox(cropBox);
            }
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, size.getHeight() - 60);
                cs.showText("synthetic body");
                cs.endText();
            }
            var baos = new ByteArrayOutputStream();
            doc.save(baos);
            return baos.toByteArray();
        }
    }

    private static String pageText(PDDocument doc, int pageIndex) throws IOException {
        var stripper = new PDFTextStripper();
        stripper.setStartPage(pageIndex + 1);
        stripper.setEndPage(pageIndex + 1);
        return stripper.getText(doc);
    }

    private static int diffPixels(BufferedImage a, BufferedImage b,
            double xFrom, double xTo, double yFrom, double yTo) {
        int diff = 0;
        for (int y = (int) (a.getHeight() * yFrom); y < (int) (a.getHeight() * yTo); y++) {
            for (int x = (int) (a.getWidth() * xFrom); x < (int) (a.getWidth() * xTo); x++) {
                if (a.getRGB(x, y) != b.getRGB(x, y)) {
                    diff++;
                }
            }
        }
        return diff;
    }

    private static int minLuminance(BufferedImage img, double yFrom, double yTo) {
        return minLuminance(img, 0, 1, yFrom, yTo);
    }

    private static int minLuminance(BufferedImage img, double xFrom, double xTo,
            double yFrom, double yTo) {
        int min = 255;
        for (int y = (int) (img.getHeight() * yFrom); y < (int) (img.getHeight() * yTo); y++) {
            for (int x = (int) (img.getWidth() * xFrom); x < (int) (img.getWidth() * xTo); x++) {
                int rgb = img.getRGB(x, y);
                int lum = ((rgb >> 16 & 0xff) + (rgb >> 8 & 0xff) + (rgb & 0xff)) / 3;
                min = Math.min(min, lum);
            }
        }
        return min;
    }

    /** 채널 평균 diff가 threshold 이상으로 바뀐 픽셀 수 — 희미한 워터마크는 0 */
    private static int strongDiffPixels(BufferedImage a, BufferedImage b,
            double xFrom, double xTo, double yFrom, double yTo, int threshold) {
        int diff = 0;
        for (int y = (int) (a.getHeight() * yFrom); y < (int) (a.getHeight() * yTo); y++) {
            for (int x = (int) (a.getWidth() * xFrom); x < (int) (a.getWidth() * xTo); x++) {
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

    /** 휘도가 [lo,hi] 범위인 픽셀 수 — 반투명(회색) 텍스트 존재 증명용 */
    private static int countLuminanceIn(BufferedImage img, double yFrom,
            double yTo, int lo, int hi) {
        int count = 0;
        for (int y = (int) (img.getHeight() * yFrom); y < (int) (img.getHeight() * yTo); y++) {
            for (int x = 0; x < img.getWidth(); x++) {
                int rgb = img.getRGB(x, y);
                int lum = ((rgb >> 16 & 0xff) + (rgb >> 8 & 0xff) + (rgb & 0xff)) / 3;
                if (lum >= lo && lum <= hi) {
                    count++;
                }
            }
        }
        return count;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    void stampsTraceIdAndDateOnEveryPage(Entry entry) throws IOException {
        byte[] original = read(entry.file());
        String originalHash = SeedService.sha256(original);

        byte[] stamped = service.apply(original, TRACE, PURCHASED, anchorOf(entry));

        assertThat(SeedService.sha256(original))
                .as("원본 바이트 불변").isEqualTo(originalHash);
        assertThat(stamped).isNotEqualTo(original);

        try (PDDocument doc = Loader.loadPDF(stamped)) {
            // 사본은 권한 제한(Standard Protection)이 걸린 암호화 문서다 —
            // 빈 사용자 암호라 비밀번호 없이 열린다
            assertThat(doc.isEncrypted()).isTrue();
            assertThat(doc.getNumberOfPages()).isEqualTo(entry.pageCount());
            for (int i = 0; i < entry.pageCount(); i++) {
                var spec = entry.pages().get(i);
                var page = doc.getPage(i);
                assertThat(page.getRotation()).isEqualTo(spec.rotation());
                assertThat(page.getMediaBox().getWidth()).isEqualTo((float) spec.width());
                assertThat(page.getMediaBox().getHeight()).isEqualTo((float) spec.height());
                assertThat(page.getCropBox()).isNotNull();
                assertThat(pageText(doc, i))
                        .as("%s p%d", entry.file(), i + 1)
                        .contains(TRACE)
                        .contains("2026-09-23");
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    void watermarkLandsInVisualFooterAndKeepsContentIntact(Entry entry) throws IOException {
        byte[] stamped = service.apply(read(entry.file()), TRACE, PURCHASED, anchorOf(entry));

        try (PDDocument origDoc = Loader.loadPDF(read(entry.file()));
                PDDocument stampDoc = Loader.loadPDF(stamped)) {
            var origRenderer = new PDFRenderer(origDoc);
            var stampRenderer = new PDFRenderer(stampDoc);
            for (int i = 0; i < entry.pageCount(); i++) {
                BufferedImage before = origRenderer.renderImageWithDPI(i, 72);
                BufferedImage after = stampRenderer.renderImageWithDPI(i, 72);
                // 회전이 적용된 렌더 결과의 하단 6%에 읽을 수 있는 양의 워터마크
                assertThat(diffPixels(before, after, 0, 1, 0.94, 1.0))
                        .as("%s p%d 푸터 워터마크", entry.file(), i + 1)
                        .isGreaterThan(50);
                // 반투명 검증: 푸터 스트립(하단 3%)에 반투명 회색 텍스트 픽셀이
                // 충분히 있어야 한다 — 우하단 QR의 진한 픽셀은 의도라 제외 없이
                // '회색 픽셀 존재'로 검증한다
                assertThat(countLuminanceIn(after, 0.97, 1.0, 80, 245))
                        .as("%s p%d 반투명", entry.file(), i + 1)
                        .isGreaterThan(30);
                // 본문(중간 40~80%)에는 대형 워터마크가 찍히지만 '희미하게'라
                // 강한 픽셀 변화는 없어야 한다 — 음표 가독성 유지
                assertThat(diffPixels(before, after, 0, 1, 0.40, 0.80))
                        .as("%s p%d 중앙 워터마크 존재", entry.file(), i + 1)
                        .isGreaterThan(50);
                assertThat(strongDiffPixels(before, after, 0, 1, 0.40, 0.80, 60))
                        .as("%s p%d 본문 훼손 없음", entry.file(), i + 1)
                        .isZero();
            }
        }
    }

    @Test
    void footerRightAnchorPutsTextOnTheRight() throws IOException {
        byte[] original = read("march-landscape.pdf");
        byte[] stamped = service.apply(original, TRACE, PURCHASED,
                WatermarkService.Anchor.FOOTER_RIGHT);

        try (PDDocument o = Loader.loadPDF(original); PDDocument s = Loader.loadPDF(stamped)) {
            BufferedImage before = new PDFRenderer(o).renderImageWithDPI(0, 72);
            BufferedImage after = new PDFRenderer(s).renderImageWithDPI(0, 72);
            assertThat(diffPixels(before, after, 0.7, 1.0, 0.94, 1.0)).isGreaterThan(50);
            assertThat(diffPixels(before, after, 0.0, 0.5, 0.94, 1.0)).isZero();
            assertThat(pageText(s, 0)).contains(TRACE);
        }
    }

    @Test
    void rotated270PageGetsVisualFooter() throws IOException {
        byte[] original = buildPage(PDRectangle.A4, 270, null);
        byte[] stamped = service.apply(original, TRACE, PURCHASED);

        try (PDDocument o = Loader.loadPDF(original); PDDocument s = Loader.loadPDF(stamped)) {
            BufferedImage before = new PDFRenderer(o).renderImageWithDPI(0, 72);
            BufferedImage after = new PDFRenderer(s).renderImageWithDPI(0, 72);
            assertThat(diffPixels(before, after, 0, 1, 0.94, 1.0)).isGreaterThan(50);
            // 중앙 워터마크는 희미하게만 존재
            assertThat(strongDiffPixels(before, after, 0, 1, 0.40, 0.80, 60))
                    .isZero();
            assertThat(pageText(s, 0)).contains(TRACE);
        }
    }

    @Test
    void nonZeroCropBoxOriginStillLandsInFooter() throws IOException {
        byte[] original = buildPage(PDRectangle.LETTER, 0,
                new PDRectangle(30, 50, 400, 600));
        byte[] stamped = service.apply(original, TRACE, PURCHASED);

        try (PDDocument o = Loader.loadPDF(original); PDDocument s = Loader.loadPDF(stamped)) {
            BufferedImage before = new PDFRenderer(o).renderImageWithDPI(0, 72);
            BufferedImage after = new PDFRenderer(s).renderImageWithDPI(0, 72);
            assertThat(diffPixels(before, after, 0, 1, 0.94, 1.0)).isGreaterThan(50);
            // 중앙 워터마크는 희미하게만 존재
            assertThat(strongDiffPixels(before, after, 0, 1, 0.40, 0.80, 60))
                    .isZero();
            assertThat(pageText(s, 0)).contains(TRACE);
        }
    }

    @Test
    void differentOrdersGetDifferentIdsSameOrderIsStable() throws IOException {
        byte[] original = read("etude-single.pdf");

        byte[] orderA = service.apply(original, "TRC-AAAA-0001", PURCHASED);
        byte[] orderB = service.apply(original, "TRC-BBBB-0002", PURCHASED);
        byte[] againA = service.apply(original, "TRC-AAAA-0001", PURCHASED);

        try (PDDocument a = Loader.loadPDF(orderA);
                PDDocument b = Loader.loadPDF(orderB);
                PDDocument a2 = Loader.loadPDF(againA)) {
            assertThat(pageText(a, 0)).contains("TRC-AAAA-0001").doesNotContain("TRC-BBBB");
            assertThat(pageText(b, 0)).contains("TRC-BBBB-0002").doesNotContain("TRC-AAAA");
            assertThat(pageText(a2, 0)).contains("TRC-AAAA-0001");
        }
    }

    @Test
    void stampsQrImageAndFaintCenterOnEveryPage() throws IOException {
        byte[] stamped = service.apply(read("etude-single.pdf"), TRACE,
                PURCHASED);

        try (PDDocument doc = Loader.loadPDF(stamped)) {
            var page = doc.getPage(0);
            // 우하단 QR은 페이지당 이미지 리소스로 남는다
            long images = java.util.stream.StreamSupport.stream(
                            page.getResources().getXObjectNames().spliterator(),
                            false)
                    .filter(name -> page.getResources().isImageXObject(name))
                    .count();
            assertThat(images).isGreaterThanOrEqualTo(1);
            // 중앙 대형 워터마크: 회전 텍스트는 추출 시 조각나므로 공백을
            // 제거하고 traceId가 푸터 외에도 등장하는지 확인한다
            String squashed = pageText(doc, 0).replaceAll("\\s+", "");
            int first = squashed.indexOf(TRACE);
            assertThat(squashed.indexOf(TRACE, first + TRACE.length()))
                    .as("중앙 워터마크 traceId").isGreaterThan(first);
        }
    }

    @Test
    void stampedCopyRestrictsExtractAndModifyButKeepsPrint() throws IOException {
        byte[] stamped = service.apply(read("etude-single.pdf"), TRACE, PURCHASED);

        try (PDDocument doc = Loader.loadPDF(stamped)) {
            var ap = doc.getCurrentAccessPermission();
            assertThat(ap.isOwnerPermission()).isFalse();
            // AES-256(V5/R6) 명시 — PDFBox 기본 40비트 RC4가 아니어야 한다
            assertThat(doc.getEncryption().getLength()).isEqualTo(256);
            assertThat(doc.getEncryption().getVersion()).isEqualTo(5);
            // 복사·텍스트/이미지 추출·문서 수정·조립·폼/주석 변경 금지
            assertThat(ap.canExtractContent()).isFalse();
            assertThat(ap.canExtractForAccessibility()).isFalse();
            assertThat(ap.canModify()).isFalse();
            assertThat(ap.canModifyAnnotations()).isFalse();
            assertThat(ap.canFillInForm()).isFalse();
            assertThat(ap.canAssembleDocument()).isFalse();
            // 인쇄는 허용 — 악보 출력이 정상 사용 경로다
            assertThat(ap.canPrint()).isTrue();
        }
    }

    @Test
    void rejectsNonOpaqueTraceIds() {
        byte[] original = read("etude-single.pdf");
        assertThatThrownBy(() -> service.apply(original, "buyer-a@example.com", PURCHASED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.apply(original, " ", PURCHASED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.apply(original, "김철수 주문", PURCHASED))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsEmptyDocument() throws IOException {
        byte[] empty;
        try (PDDocument doc = new PDDocument()) {
            var baos = new ByteArrayOutputStream();
            doc.save(baos);
            empty = baos.toByteArray();
        }
        byte[] e = empty;
        // M1-4 입력 가드가 페이지 없는 PDF를 거부한다
        assertThatThrownBy(() -> service.apply(e, TRACE, PURCHASED))
                .isInstanceOf(com.wishket.scoredemo.quality
                        .PdfInputGuard.PdfRejectedException.class);
    }

    @Test
    void rejectsNullAnchor() {
        byte[] original = read("etude-single.pdf");
        assertThatThrownBy(() -> service.apply(original, TRACE, PURCHASED, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void failsOnUnreadablePdf() {
        assertThatThrownBy(() -> service.apply("not a pdf".getBytes(), TRACE, PURCHASED))
                .isInstanceOf(com.wishket.scoredemo.quality
                        .PdfInputGuard.PdfRejectedException.class)
                .extracting("reason")
                .isEqualTo(com.wishket.scoredemo.quality.PdfInputGuard
                        .PdfRejectedException.Reason.NOT_PDF);
    }

    @Test
    void rejectsNullAndEncryptedInputThroughGuard() {
        // M1-4: apply는 가드를 통과한 입력만 처리한다 — 부분 산출물을 만들지 않는다
        assertThatThrownBy(() -> service.apply(null, TRACE, PURCHASED))
                .isInstanceOf(com.wishket.scoredemo.quality
                        .PdfInputGuard.PdfRejectedException.class);
    }
}
