package com.wishket.scoredemo.watermark;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.util.Objects;
import java.util.regex.Pattern;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDPageContentStream.AppendMode;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;
import org.apache.pdfbox.util.Matrix;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.wishket.scoredemo.quality.PdfInputGuard;

/**
 * 주문 단위 사본에 페이지별 추적 워터마크를 입힌다(M1-1).
 *
 * <p>입력 원본 바이트는 변경하지 않고 새 바이트를 반환한다. 텍스트는 각 페이지의
 * 시각적 푸터 여백에 반투명 회색으로 그리며, 페이지 /Rotate 값에 따라 좌표를 변환해
 * 가로·회전·혼합 크기에서도 시각 하단에 위치한다. traceId는 불투명 토큰만 허용한다 —
 * 개인정보가 포함된 문자열은 거부한다.
 */
@Service
public class WatermarkService {

    public enum Anchor { FOOTER_CENTER, FOOTER_RIGHT }

    /** 불투명 추적 ID만 허용 — 공백/@/한글 등 PII가 들어갈 수 있는 문자는 불가 */
    private static final Pattern TRACE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{3,63}");

    private static final float FONT_SIZE = 7.5f;
    private static final float FOOTER_Y = 14f;
    private static final float MARGIN_X = 16f;

    private final PdfInputGuard inputGuard;

    public WatermarkService() {
        this(new PdfInputGuard());
    }

    @Autowired
    public WatermarkService(PdfInputGuard inputGuard) {
        this.inputGuard = inputGuard;
    }

    public byte[] apply(byte[] originalPdf, String traceId, LocalDate purchasedAt)
            throws IOException {
        return apply(originalPdf, traceId, purchasedAt, Anchor.FOOTER_CENTER);
    }

    public byte[] apply(byte[] originalPdf, String traceId, LocalDate purchasedAt,
            Anchor anchor) throws IOException {
        Objects.requireNonNull(purchasedAt, "purchasedAt");
        if (traceId == null || !TRACE_ID.matcher(traceId).matches()) {
            throw new IllegalArgumentException(
                    "traceId는 불투명 토큰이어야 합니다(영숫자/._-, 4~64자)");
        }
        String line = traceId + "  |  " + purchasedAt;
        Objects.requireNonNull(anchor, "anchor");
        // M1-4: 위험/비지원 입력은 여기서 거부 (null 포함 — EMPTY로 통일)
        inputGuard.check(originalPdf);

        try (PDDocument doc = Loader.loadPDF(originalPdf)) {
            PDFont font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            float textWidth = font.getStringWidth(line) / 1000f * FONT_SIZE;
            var alpha = new PDExtendedGraphicsState();
            alpha.setNonStrokingAlphaConstant(0.35f);
            alpha.setStrokingAlphaConstant(0.35f);

            for (PDPage page : doc.getPages()) {
                stamp(doc, page, font, alpha, line, textWidth, anchor);
            }
            var out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    private void stamp(PDDocument doc, PDPage page, PDFont font,
            PDExtendedGraphicsState alpha, String line, float textWidth, Anchor anchor)
            throws IOException {
        PDRectangle box = page.getCropBox();
        float llx = box.getLowerLeftX();
        float lly = box.getLowerLeftY();
        float w = box.getWidth();
        float h = box.getHeight();
        int rotation = page.getRotation();

        // /Rotate 적용 후의 시각적 페이지 크기
        boolean swapped = rotation == 90 || rotation == 270;
        float visualW = swapped ? h : w;

        float x = anchor == Anchor.FOOTER_RIGHT
                ? visualW - MARGIN_X - textWidth
                : (visualW - textWidth) / 2f;

        try (PDPageContentStream cs = new PDPageContentStream(
                doc, page, AppendMode.APPEND, true, true)) {
            // 시각 좌표계로 변환: 시각 원점(좌하단)이 사용자 공간의 어느 점인지
            // 회전별로 맞추고, 시각 +x가 사용자 공간의 어느 축인지 회전시킨다
            switch (rotation) {
                case 90 -> cs.transform(
                        Matrix.getRotateInstance(Math.toRadians(90), llx + w, lly));
                case 180 -> cs.transform(
                        Matrix.getRotateInstance(Math.toRadians(180), llx + w, lly + h));
                case 270 -> cs.transform(
                        Matrix.getRotateInstance(Math.toRadians(270), llx, lly + h));
                default -> cs.transform(Matrix.getTranslateInstance(llx, lly));
            }
            cs.setGraphicsStateParameters(alpha);
            cs.setNonStrokingColor(0.25f, 0.25f, 0.25f);
            cs.beginText();
            cs.setFont(font, FONT_SIZE);
            cs.newLineAtOffset(x, FOOTER_Y);
            cs.showText(line);
            cs.endText();
        }
    }
}
