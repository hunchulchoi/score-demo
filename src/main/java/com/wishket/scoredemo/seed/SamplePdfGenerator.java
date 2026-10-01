package com.wishket.scoredemo.seed;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import javax.imageio.ImageIO;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.util.Matrix;

import tools.jackson.databind.ObjectMapper;
import com.wishket.scoredemo.seed.SampleManifest.Entry;
import com.wishket.scoredemo.seed.SampleManifest.PageSpec;

/**
 * 합성 악보 PDF 샘플 생성기. 라이선스 문제가 없는 벡터 오선보+음표만 그린다.
 * 사용: ./gradlew generateSamples  (산출: src/main/resources/samples/)
 */
public final class SamplePdfGenerator {

    private static final PDType1Font TITLE =
            new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
    private static final PDType1Font BODY =
            new PDType1Font(Standard14Fonts.FontName.HELVETICA);

    private record Spec(String productId, String file, String title, PDRectangle size,
                        int pageCount, int[] rotations, boolean withImage,
                        String watermarkAnchor, String description) {}

    public static void main(String[] args) throws Exception {
        Path out = Path.of(args.length > 0 ? args[0] : "src/main/resources/samples");
        Files.createDirectories(out);

        PDRectangle a4 = PDRectangle.A4;
        PDRectangle a4Landscape = new PDRectangle(a4.getHeight(), a4.getWidth());
        PDRectangle letter = PDRectangle.LETTER;

        List<Spec> specs = List.of(
                new Spec("prod-score-001", "etude-single.pdf", "Etude No.1 (Synthetic)",
                        a4, 1, new int[]{0}, false, "footer-center",
                        "단일 페이지 세로 A4"),
                new Spec("prod-score-002", "sonata-multi.pdf", "Sonata Demo (Synthetic)",
                        a4, 3, new int[]{0, 0, 0}, false, "footer-center",
                        "3페이지 세로 A4"),
                new Spec("prod-score-003", "march-landscape.pdf", "March Demo (Synthetic)",
                        a4Landscape, 2, new int[]{0, 0}, false, "footer-right",
                        "가로 A4 2페이지"),
                new Spec("prod-score-004", "waltz-rotated.pdf", "Waltz Demo (Synthetic)",
                        a4, 2, new int[]{90, 180}, false, "footer-center",
                        "페이지별 회전 90/180도"),
                new Spec("prod-score-005", "cover-with-image.pdf", "Cover Demo (Synthetic)",
                        a4, 2, new int[]{0, 0}, true, "footer-center",
                        "텍스트+이미지 혼합"),
                new Spec("prod-score-006", "letter-size.pdf", "Letter Demo (Synthetic)",
                        letter, 1, new int[]{0}, false, "footer-center",
                        "Letter 크기 단일 페이지"),
                new Spec("prod-score-007", "mixed-sizes.pdf", "Mixed Demo (Synthetic)",
                        a4, 2, new int[]{0, 0}, false, "footer-center",
                        "페이지마다 크기가 다른 파일(2p는 가로)"));

        List<Entry> entries = new ArrayList<>();
        for (Spec s : specs) {
            byte[] pdf = render(s);
            Path file = out.resolve(s.file());
            Files.write(file, pdf);
            entries.add(new Entry(s.productId(), s.file(), "originals/" + s.file(),
                    1, SeedService.sha256(pdf), s.pageCount(),
                    pageSpecs(s), s.watermarkAnchor(), s.description()));
        }
        new ObjectMapper().writerWithDefaultPrettyPrinter()
                .writeValue(out.resolve("manifest.json").toFile(), entries);
        System.out.println("생성 완료: " + out.toAbsolutePath() + " (" + entries.size() + "종)");
    }

    private static List<PageSpec> pageSpecs(Spec s) {
        List<PageSpec> pages = new ArrayList<>();
        for (int i = 0; i < s.pageCount(); i++) {
            PDRectangle size = ("mixed-sizes.pdf".equals(s.file()) && i == 1)
                    ? new PDRectangle(s.size().getHeight(), s.size().getWidth())
                    : s.size();
            pages.add(new PageSpec(size.getWidth(), size.getHeight(), s.rotations()[i]));
        }
        return pages;
    }

    private static byte[] render(Spec s) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDImageXObject image = null;
            if (s.withImage()) {
                image = PDImageXObject.createFromByteArray(
                        doc, syntheticImage(), "synthetic");
            }
            List<PageSpec> specs = pageSpecs(s);
            for (int i = 0; i < s.pageCount(); i++) {
                PageSpec ps = specs.get(i);
                PDPage page = new PDPage(new PDRectangle((float) ps.width(), (float) ps.height()));
                page.setRotation(ps.rotation());
                doc.addPage(page);
                drawPage(doc, page, s, i, image);
            }
            var baos = new ByteArrayOutputStream();
            doc.save(baos);
            return baos.toByteArray();
        }
    }

    private static void drawPage(PDDocument doc, PDPage page, Spec s, int pageIdx,
                                 PDImageXObject image) throws IOException {
        float w = page.getMediaBox().getWidth();
        float h = page.getMediaBox().getHeight();
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            cs.beginText();
            cs.setFont(TITLE, 18);
            cs.newLineAtOffset(50, h - 60);
            cs.showText(s.title() + "  p." + (pageIdx + 1));
            cs.endText();

            cs.beginText();
            cs.setFont(BODY, 9);
            cs.newLineAtOffset(50, h - 80);
            cs.showText("SYNTHETIC SAMPLE - not a real score. Watermark anchor: "
                    + s.watermarkAnchor());
            cs.endText();

            if (image != null && pageIdx == 0) {
                cs.drawImage(image, w - 170, h - 240, 120, 120);
            }

            // 오선보 4단: 각 단에 5선 + 음표 몇 개
            float staffTop = h - 140;
            for (int staff = 0; staff < 4; staff++) {
                float top = staffTop - staff * 120;
                for (int line = 0; line < 5; line++) {
                    cs.moveTo(50, top - line * 8);
                    cs.lineTo(w - 50, top - line * 8);
                }
                cs.stroke();
                for (int n = 0; n < 8; n++) {
                    float x = 70 + n * (w - 140) / 8f;
                    float y = top - 8 - (n % 5) * 4;
                    note(cs, x, y);
                }
            }

            // 워터마크 앵커 표시 위치(푸터)에 기준선 — 실제 워터마크가 놓이는
            // 시각 푸터의 선언된 앵커 자리에 맞춘다(회전 페이지 포함)
            String marker = "anchor=" + s.watermarkAnchor();
            float markerWidth = BODY.getStringWidth(marker) / 1000f * 8;
            int rotation = page.getRotation();
            boolean swapped = rotation == 90 || rotation == 270;
            float visualW = swapped ? h : w;
            float mx = "footer-right".equals(s.watermarkAnchor())
                    ? visualW - 16 - markerWidth
                    : (visualW - markerWidth) / 2f;
            switch (rotation) {
                case 90 -> cs.transform(
                        Matrix.getRotateInstance(Math.toRadians(90), w, 0));
                case 180 -> cs.transform(
                        Matrix.getRotateInstance(Math.toRadians(180), w, h));
                case 270 -> cs.transform(
                        Matrix.getRotateInstance(Math.toRadians(270), 0, h));
                default -> { }
            }
            cs.beginText();
            cs.setFont(BODY, 8);
            cs.newLineAtOffset(mx, 40);
            cs.showText(marker);
            cs.endText();
        }
    }

    /** 채워진 음표 머리(타원) + 꼬리 선. */
    private static void note(PDPageContentStream cs, float x, float y) throws IOException {
        // 타원을 4개 베지어로 근사
        float rx = 5f, ry = 3.5f, k = 0.5523f;
        cs.moveTo(x + rx, y);
        cs.curveTo(x + rx, y + ry * k, x + rx * k, y + ry, x, y + ry);
        cs.curveTo(x - rx * k, y + ry, x - rx, y + ry * k, x - rx, y);
        cs.curveTo(x - rx, y - ry * k, x - rx * k, y - ry, x, y - ry);
        cs.curveTo(x + rx * k, y - ry, x + rx, y - ry * k, x + rx, y);
        cs.fill();
        cs.moveTo(x + rx, y);
        cs.lineTo(x + rx, y + 28);
        cs.stroke();
    }

    /** 합성 표지용 PNG — 단순 격자 패턴. */
    private static byte[] syntheticImage() {
        var img = new BufferedImage(120, 120, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 120; y++) {
            for (int x = 0; x < 120; x++) {
                img.setRGB(x, y, ((x / 12 + y / 12) % 2 == 0) ? 0x336699 : 0xEEEEEE);
            }
        }
        var baos = new ByteArrayOutputStream();
        try {
            ImageIO.write(img, "png", baos);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return baos.toByteArray();
    }
}
