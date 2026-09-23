package com.wishket.scoredemo.quality;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Calendar;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import com.wishket.scoredemo.quality.PdfInputGuard.PdfRejectedException;
import com.wishket.scoredemo.seed.SampleManifest;

/**
 * M1-4: 비지원·위험 PDF 입력 정책 — 암호화/서명/손상/초대형/비PDF를 사전 거부.
 */
class PdfInputGuardTest {

    private final PdfInputGuard guard = new PdfInputGuard();

    private static byte[] read(String file) {
        try (var in = new PathMatchingResourcePatternResolver()
                .getResource("classpath:samples/" + file).getInputStream()) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] buildPdf(java.util.function.Consumer<PDDocument> customizer) {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                cs.moveTo(50, 700);
                cs.lineTo(500, 700);
                cs.stroke();
            }
            customizer.accept(doc);
            var baos = new ByteArrayOutputStream();
            doc.save(baos);
            return baos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static java.util.stream.Stream<String> allSamples() {
        return SampleManifest.load().entries().stream().map(SampleManifest.Entry::file);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allSamples")
    void allSamplesPass(String file) {
        assertThatCode(() -> guard.check(read(file))).doesNotThrowAnyException();
    }

    @Test
    void emptyInputRejected() {
        assertThatThrownBy(() -> guard.check(new byte[0]))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason").isEqualTo(PdfRejectedException.Reason.EMPTY);
        assertThatThrownBy(() -> guard.check(null))
                .isInstanceOf(PdfRejectedException.class);
    }

    @Test
    void nonPdfMagicRejected() {
        assertThatThrownBy(() -> guard.check("이건 PDF가 아닙니다".getBytes()))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason").isEqualTo(PdfRejectedException.Reason.NOT_PDF);
        // 매직보다 짧은 입력도 크래시 없이 거부
        assertThatThrownBy(() -> guard.check("%P".getBytes()))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason").isEqualTo(PdfRejectedException.Reason.NOT_PDF);
    }

    @Test
    void leadingJunkBeforePdfHeaderAccepted() {
        // 사양상 %PDF- 헤더는 처음 1024B 안에 오면 유효
        byte[] valid = read("etude-single.pdf");
        byte[] padded = new byte[valid.length + 100];
        java.util.Arrays.fill(padded, 0, 100, (byte) ' ');
        System.arraycopy(valid, 0, padded, 100, valid.length);
        assertThatCode(() -> guard.check(padded)).doesNotThrowAnyException();
    }

    @Test
    void pdfMagicButGarbageRejectedAsCorrupt() {
        assertThatThrownBy(() -> guard.check("%PDF-1.4 garbage".getBytes()))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason").isEqualTo(PdfRejectedException.Reason.CORRUPT);
    }

    @Test
    void oversizedRejected() {
        var tight = new PdfInputGuard(1024); // 1KB 제한
        assertThatThrownBy(() -> tight.check(read("etude-single.pdf")))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason").isEqualTo(PdfRejectedException.Reason.TOO_LARGE);
    }

    @Test
    void encryptedPdfRejected() {
        byte[] encrypted = buildPdf(doc -> {
            var policy = new StandardProtectionPolicy("owner-pw", "",
                    new org.apache.pdfbox.pdmodel.encryption.AccessPermission());
            policy.setEncryptionKeyLength(128);
            try {
                doc.protect(policy);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        assertThatThrownBy(() -> guard.check(encrypted))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason").isEqualTo(PdfRejectedException.Reason.ENCRYPTED);
    }

    @Test
    void userPasswordPdfRejected() {
        // 사용자 비밀번호가 걸린 PDF는 InvalidPasswordException 경로로 ENCRYPTED
        byte[] encrypted = buildPdf(doc -> {
            var policy = new StandardProtectionPolicy("owner-pw", "user-pw",
                    new org.apache.pdfbox.pdmodel.encryption.AccessPermission());
            policy.setEncryptionKeyLength(128);
            try {
                doc.protect(policy);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        assertThatThrownBy(() -> guard.check(encrypted))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason").isEqualTo(PdfRejectedException.Reason.ENCRYPTED);
    }

    @Test
    void signedPdfRejected() {
        byte[] signed = buildPdf(doc -> {
            var sig = new PDSignature();
            sig.setFilter(PDSignature.FILTER_ADOBE_PPKLITE);
            sig.setSubFilter(PDSignature.SUBFILTER_ADBE_PKCS7_DETACHED);
            sig.setName("demo signer");
            sig.setSignDate(Calendar.getInstance());
            try {
                doc.addSignature(sig); // 서명 딕셔너리만 부착
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        assertThatThrownBy(() -> guard.check(signed))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason").isEqualTo(PdfRejectedException.Reason.SIGNED);
    }

    @Test
    void unsignedSignatureFieldRejectedConservatively() {
        // 서명 딕셔너리 없이 서명 "필드"만 있는 문서도 보수적으로 거부
        byte[] fieldOnly = buildPdf(doc -> {
            try {
                var acroForm = new org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm(doc);
                doc.getDocumentCatalog().setAcroForm(acroForm);
                var sigField = new org.apache.pdfbox.pdmodel.interactive.form
                        .PDSignatureField(acroForm);
                acroForm.getFields().add(sigField);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        assertThatThrownBy(() -> guard.check(fieldOnly))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason").isEqualTo(PdfRejectedException.Reason.SIGNED);
    }

    @Test
    void damagedInternalsRejected() {
        // 페이지 트리/객체 구간을 통째로 파괴 — 로드 또는 페이지 접근에서 실패해야 함
        byte[] damaged = read("etude-single.pdf").clone();
        for (int i = (int) (damaged.length * 0.60);
                i < (int) (damaged.length * 0.90); i++) {
            damaged[i] = 0;
        }
        assertThatThrownBy(() -> guard.check(damaged))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason")
                .isIn(PdfRejectedException.Reason.CORRUPT,
                        PdfRejectedException.Reason.PAGE_CORRUPT);
    }

    @Test
    void zeroPagePdfRejected() {
        byte[] empty;
        try (PDDocument doc = new PDDocument()) {
            var baos = new ByteArrayOutputStream();
            doc.save(baos);
            empty = baos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        assertThatThrownBy(() -> guard.check(empty))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason").isEqualTo(PdfRejectedException.Reason.CORRUPT);
    }

    @Test
    void oversizedDecodedContentRejected() {
        // 디코딩 콘텐츠 상한 초과는 입력 크기와 무관하게 TOO_LARGE — 압축 폭탄 방어
        var tightGuard = new PdfInputGuard(
                PdfInputGuard.DEFAULT_MAX_BYTES, 1024);
        assertThatThrownBy(() -> tightGuard.check(read("etude-single.pdf")))
                .isInstanceOf(PdfRejectedException.class)
                .extracting("reason").isEqualTo(PdfRejectedException.Reason.TOO_LARGE);
    }

    @Test
    void invalidMaxBytesRejected() {
        assertThatThrownBy(() -> new PdfInputGuard(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PdfInputGuard(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
