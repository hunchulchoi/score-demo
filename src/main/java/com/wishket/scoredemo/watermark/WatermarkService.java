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
    // 중앙 워터마크: 큰 글씨·대각선·희미하게 (요구: 가독성보다 추적 표시)
    private static final float CENTER_SIZE = 42f;
    private static final float CENTER_ALPHA = 0.12f;
    private static final double CENTER_ANGLE = Math.toRadians(45);
    // QR: 우하단 — 스캔 대비로 진하게
    private static final float QR_SIZE = 44f;
    private static final float QR_MARGIN = 12f;
    private static final float QR_ALPHA = 0.85f;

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
            // 중앙 희미 워터마크 + 우하단 QR용 상태·리소스
            var faint = new PDExtendedGraphicsState();
            faint.setNonStrokingAlphaConstant(CENTER_ALPHA);
            faint.setStrokingAlphaConstant(CENTER_ALPHA);
            var qrAlpha = new PDExtendedGraphicsState();
            qrAlpha.setNonStrokingAlphaConstant(QR_ALPHA);
            qrAlpha.setStrokingAlphaConstant(QR_ALPHA);
            var qrImage = makeQr(doc, "SCOREPDF:" + traceId);
            float centerWidth = font.getStringWidth(traceId) / 1000f * CENTER_SIZE;

            for (PDPage page : doc.getPages()) {
                stamp(doc, page, font, alpha, line, textWidth, anchor);
                stampCenter(doc, page, font, faint, traceId, centerWidth);
                stampQr(doc, page, qrAlpha, qrImage);
            }
            // 사본 권한 정책: 복사·텍스트/이미지 추출·수정·조립·폼/주석 변경 차단,
            // 인쇄 허용(악보 출력이 정상 사용 경로다)
            CopyProtection.apply(doc);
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
            toVisualSpace(cs, llx, lly, w, h, rotation);
            cs.setGraphicsStateParameters(alpha);
            cs.setNonStrokingColor(0.25f, 0.25f, 0.25f);
            cs.beginText();
            cs.setFont(font, FONT_SIZE);
            cs.newLineAtOffset(x, FOOTER_Y);
            cs.showText(line);
            cs.endText();
        }
    }

    /** 페이지 중앙에 대각선·희미한 대형 워터마크(traceId)를 놓는다. */
    private void stampCenter(PDDocument doc, PDPage page, PDFont font,
            PDExtendedGraphicsState faint, String traceId, float textWidth)
            throws IOException {
        PDRectangle box = page.getCropBox();
        int rotation = page.getRotation();
        boolean swapped = rotation == 90 || rotation == 270;
        float visualW = swapped ? box.getHeight() : box.getWidth();
        float visualH = swapped ? box.getWidth() : box.getHeight();

        try (PDPageContentStream cs = new PDPageContentStream(
                doc, page, AppendMode.APPEND, true, true)) {
            toVisualSpace(cs, box.getLowerLeftX(), box.getLowerLeftY(),
                    box.getWidth(), box.getHeight(), rotation);
            cs.setGraphicsStateParameters(faint);
            cs.setNonStrokingColor(0.2f, 0.2f, 0.2f);
            // 페이지 중심에서 45° 회전 — 회전한 좌표계의 원점이 중심이라
            // 텍스트는 폭의 절반만큼 왼쪽·베이스라인 소폭 아래에 놓는다
            cs.transform(Matrix.getRotateInstance(CENTER_ANGLE,
                    visualW / 2f, visualH / 2f));
            cs.beginText();
            cs.setFont(font, CENTER_SIZE);
            cs.newLineAtOffset(-textWidth / 2f, -CENTER_SIZE * 0.18f);
            cs.showText(traceId);
            cs.endText();
        }
    }

    /** 우하단에 traceId를 담은 QR을 놓는다. */
    private void stampQr(PDDocument doc, PDPage page,
            PDExtendedGraphicsState alpha,
            org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject qr)
            throws IOException {
        PDRectangle box = page.getCropBox();
        int rotation = page.getRotation();
        boolean swapped = rotation == 90 || rotation == 270;
        float visualW = swapped ? box.getHeight() : box.getWidth();

        try (PDPageContentStream cs = new PDPageContentStream(
                doc, page, AppendMode.APPEND, true, true)) {
            toVisualSpace(cs, box.getLowerLeftX(), box.getLowerLeftY(),
                    box.getWidth(), box.getHeight(), rotation);
            cs.setGraphicsStateParameters(alpha);
            cs.drawImage(qr, visualW - QR_MARGIN - QR_SIZE, QR_MARGIN,
                    QR_SIZE, QR_SIZE);
        }
    }

    /** 시각 좌표계로 변환: 시각 원점(좌하단)이 사용자 공간의 어느 점인지
     * 회전별로 맞추고, 시각 +x가 사용자 공간의 어느 축인지 회전시킨다. */
    private static void toVisualSpace(PDPageContentStream cs, float llx,
            float lly, float w, float h, int rotation) throws IOException {
        switch (rotation) {
            case 90 -> cs.transform(
                    Matrix.getRotateInstance(Math.toRadians(90), llx + w, lly));
            case 180 -> cs.transform(
                    Matrix.getRotateInstance(Math.toRadians(180), llx + w, lly + h));
            case 270 -> cs.transform(
                    Matrix.getRotateInstance(Math.toRadians(270), llx, lly + h));
            default -> cs.transform(Matrix.getTranslateInstance(llx, lly));
        }
    }

    /** zxing으로 QR 비트맵을 만들어 PDF 이미지로 변환한다.
     * 페이로드는 불투명 식별자만 넣는다(구매자 정보·URL 없음). */
    private static org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject makeQr(
            PDDocument doc, String payload) throws IOException {
        try {
            var matrix = new com.google.zxing.qrcode.QRCodeWriter()
                    .encode(payload, com.google.zxing.BarcodeFormat.QR_CODE,
                            128, 128);
            var img = new java.awt.image.BufferedImage(matrix.getWidth(),
                    matrix.getHeight(), java.awt.image.BufferedImage.TYPE_BYTE_GRAY);
            for (int y = 0; y < matrix.getHeight(); y++) {
                for (int x = 0; x < matrix.getWidth(); x++) {
                    img.setRGB(x, y, matrix.get(x, y)
                            ? 0xFF000000 : 0xFFFFFFFF);
                }
            }
            return org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
                    .createFromImage(doc, img);
        } catch (com.google.zxing.WriterException e) {
            throw new IOException("QR 생성 실패", e);
        }
    }
}
