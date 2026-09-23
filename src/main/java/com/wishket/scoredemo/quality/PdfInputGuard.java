package com.wishket.scoredemo.quality;

import java.io.IOException;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

import com.wishket.scoredemo.quality.PdfInputGuard.PdfRejectedException.Reason;

/**
 * M1-4: 비지원·위험 PDF 입력의 사전 감지와 보수적 거부.
 *
 * <p>처리 가능: 일반 PDF(암호 없음·서명 없음·파싱 가능).
 * 차단: 빈 입력, 크기 초과, 비PDF 매직, 손상 파일, 암호화, 디지털 서명
 * (워터마크 추가는 서명을 깨뜨리므로 성공처럼 반환하면 안 됨), 페이지 콘텐츠 파싱 실패.
 *
 * <p>모든 판독은 try-with-resources로 닫고 임시파일을 쓰지 않는다.
 */
@Component
public class PdfInputGuard {

    /** MVP 입력 크기 상한 — 합성 악보 기준으로 충분히 여유 있는 값 */
    public static final long DEFAULT_MAX_BYTES = 50L * 1024 * 1024;

    /** 디코딩된 콘텐츠 스트림의 상한 — 압축 해제 폭탄 방어 */
    private static final long MAX_DECODED_STREAM_BYTES = 64L * 1024 * 1024;

    /** PDF 사양상 %PDF- 헤더 앞에 올 수 있는 선행 바이트 최대치(1024B) */
    private static final int MAGIC_SCAN_BYTES = 1024;

    private static final byte[] PDF_MAGIC = {'%', 'P', 'D', 'F', '-'};

    private final long maxBytes;
    private final long maxDecodedStreamBytes;

    public PdfInputGuard() {
        this(DEFAULT_MAX_BYTES);
    }

    public PdfInputGuard(long maxBytes) {
        this(maxBytes, MAX_DECODED_STREAM_BYTES);
    }

    PdfInputGuard(long maxBytes, long maxDecodedStreamBytes) {
        if (maxBytes <= 0 || maxDecodedStreamBytes <= 0) {
            throw new IllegalArgumentException("크기 상한은 양수여야 합니다");
        }
        this.maxBytes = maxBytes;
        this.maxDecodedStreamBytes = maxDecodedStreamBytes;
    }

    public void check(byte[] input) throws PdfRejectedException {
        if (input == null || input.length == 0) {
            throw new PdfRejectedException(Reason.EMPTY, "입력이 비어 있습니다");
        }
        if (input.length > maxBytes) {
            throw new PdfRejectedException(Reason.TOO_LARGE,
                    "PDF 크기 초과: " + input.length + " > " + maxBytes);
        }
        if (!hasPdfMagic(input)) {
            throw new PdfRejectedException(Reason.NOT_PDF, "PDF 매직바이트가 아닙니다");
        }
        try (PDDocument doc = Loader.loadPDF(input)) {
            if (doc.isEncrypted()) {
                throw new PdfRejectedException(Reason.ENCRYPTED, "암호화된 PDF입니다");
            }
            // 서명 딕셔너리 또는 서명 필드가 있으면 보수적으로 거부 —
            // 워터마크 추가는 서명을 무효화하므로 깨뜨린 결과를 내지 않는다
            if (doc.getLastSignatureDictionary() != null
                    || !doc.getSignatureFields().isEmpty()) {
                throw new PdfRejectedException(Reason.SIGNED, "서명된 PDF는 지원하지 않습니다");
            }
            if (doc.getNumberOfPages() == 0) {
                throw new PdfRejectedException(Reason.CORRUPT, "페이지가 없는 PDF입니다");
            }
            checkPages(doc);
        } catch (PdfRejectedException e) {
            throw e;
        } catch (InvalidPasswordException e) {
            throw new PdfRejectedException(Reason.ENCRYPTED, "비밀번호가 필요한 PDF입니다", e);
        } catch (IOException | RuntimeException e) {
            throw new PdfRejectedException(Reason.CORRUPT, "손상된 PDF입니다", e);
        }
    }

    /** 각 페이지의 콘텐츠 스트림이 실제로 파싱되는지 확인한다. */
    private void checkPages(PDDocument doc) throws IOException {
        var stripper = new PDFTextStripper();
        for (int i = 0; i < doc.getNumberOfPages(); i++) {
            try {
                if (doc.getPage(i).getMediaBox() == null) {
                    throw new PdfRejectedException(Reason.PAGE_CORRUPT,
                            "페이지 박스 없음: p" + (i + 1));
                }
                // 콘텐츠 스트림 디코딩 강제 — 깨진 필터/데이터는 여기서 드러난다.
                // 상한을 두어 압축 해제 폭탄으로 메모리가 고갈되지 않게 한다
                try (var in = doc.getPage(i).getContents()) {
                    if (in != null) {
                        var buf = new byte[8192];
                        long decoded = 0;
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            decoded += n;
                            if (decoded > maxDecodedStreamBytes) {
                                throw new PdfRejectedException(Reason.TOO_LARGE,
                                        "페이지 콘텐츠 디코딩 크기 초과: p" + (i + 1));
                            }
                        }
                    }
                }
                stripper.setStartPage(i + 1);
                stripper.setEndPage(i + 1);
                stripper.getText(doc);
            } catch (PdfRejectedException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                throw new PdfRejectedException(Reason.PAGE_CORRUPT,
                        "페이지 파싱 실패: p" + (i + 1), e);
            }
        }
    }

    private static boolean hasPdfMagic(byte[] input) {
        // 사양상 %PDF- 헤더는 선행 바이너리/공백을 포함해 최대 1024B 뒤에 올 수 있다
        int limit = Math.min(input.length, MAGIC_SCAN_BYTES);
        for (int start = 0; start + PDF_MAGIC.length <= limit; start++) {
            boolean match = true;
            for (int i = 0; i < PDF_MAGIC.length; i++) {
                if (input[start + i] != PDF_MAGIC[i]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return true;
            }
        }
        return false;
    }

    /** 명확한 거부 사유 — HTTP 4xx 매핑용 코드를 갖는다. */
    public static class PdfRejectedException extends IOException {
        public enum Reason {
            EMPTY, TOO_LARGE, NOT_PDF, ENCRYPTED, SIGNED, CORRUPT, PAGE_CORRUPT
        }

        private final Reason reason;

        public PdfRejectedException(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }

        public PdfRejectedException(Reason reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        public Reason getReason() {
            return reason;
        }
    }
}
