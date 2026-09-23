package com.wishket.scoredemo.seed;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import tools.jackson.databind.ObjectMapper;

/**
 * 커밋된 합성 악보 샘플과 manifest.json의 일치성 검증.
 * manifest의 sha256·페이지 수·회전·크기가 실제 PDF와 같아야 한다.
 */
class SampleManifestTest {

    private static final PathMatchingResourcePatternResolver RESOLVER =
            new PathMatchingResourcePatternResolver();

    private List<SampleManifest.Entry> manifest() {
        return SampleManifest.load().entries();
    }

    @Test
    void manifestHasFiveToTenEntriesWithUniqueProductIds() {
        List<SampleManifest.Entry> entries = manifest();
        assertThat(entries).hasSizeBetween(5, 10);
        assertThat(entries).extracting(SampleManifest.Entry::productId).doesNotHaveDuplicates();
        assertThat(entries).extracting(SampleManifest.Entry::objectKey).doesNotHaveDuplicates();
        assertThat(entries).allSatisfy(e -> {
            assertThat(e.watermarkAnchor()).isNotBlank();
            assertThat(e.objectKey()).doesNotContain("@").doesNotContain(" ");
        });
    }

    @Test
    void manifestCoversRequiredVariations() {
        List<SampleManifest.Entry> entries = manifest();
        assertThat(entries).anySatisfy(e -> assertThat(e.pageCount()).isEqualTo(1));
        assertThat(entries).anySatisfy(e -> assertThat(e.pageCount()).isGreaterThan(1));
        assertThat(entries).anySatisfy(e ->
                assertThat(e.pages()).anySatisfy(p -> assertThat(p.rotation()).isNotZero()));
        // 가로(landscape) 페이지 존재
        assertThat(entries).anySatisfy(e ->
                assertThat(e.pages()).anySatisfy(p -> assertThat(p.width()).isGreaterThan(p.height())));
        // Letter(612x792pt), 혼합 크기, footer-right 앵커, 이미지 포함
        assertThat(entries).anySatisfy(e -> assertThat(e.pages())
                .allSatisfy(p -> {
                    assertThat(p.width()).isEqualTo(612.0);
                    assertThat(p.height()).isEqualTo(792.0);
                }));
        assertThat(entries).anySatisfy(e -> {
            assertThat(e.pageCount()).isGreaterThan(1);
            assertThat(e.pages().get(0).width()).isNotEqualTo(e.pages().get(1).width());
        });
        assertThat(entries).anySatisfy(e ->
                assertThat(e.watermarkAnchor()).isEqualTo("footer-right"));
    }

    @Test
    void imageSampleActuallyEmbedsAnImage() throws Exception {
        var e = manifest().stream()
                .filter(x -> x.file().equals("cover-with-image.pdf")).findFirst().orElseThrow();
        try (InputStream in = RESOLVER.getResource("classpath:samples/" + e.file())
                .getInputStream();
             PDDocument doc = Loader.loadPDF(in.readAllBytes())) {
            assertThat(doc.getPage(0).getResources().getXObjectNames().iterator().hasNext())
                    .as("이미지 XObject 존재").isTrue();
        }
    }

    @Test
    void everySampleMatchesManifest() throws Exception {
        for (SampleManifest.Entry e : manifest()) {
            byte[] bytes;
            try (InputStream in = RESOLVER.getResource("classpath:samples/" + e.file())
                    .getInputStream()) {
                bytes = in.readAllBytes();
            }
            assertThat(sha256(bytes)).as("%s sha256", e.file()).isEqualTo(e.sha256());

            try (PDDocument doc = Loader.loadPDF(bytes)) {
                assertThat(doc.getNumberOfPages()).as("%s pageCount", e.file())
                        .isEqualTo(e.pageCount());
                assertThat(e.pages()).hasSize(e.pageCount());
                for (int i = 0; i < e.pageCount(); i++) {
                    var page = doc.getPage(i);
                    var spec = e.pages().get(i);
                    assertThat(page.getMediaBox().getWidth())
                            .as("%s p%d width", e.file(), i).isEqualTo((float) spec.width());
                    assertThat(page.getMediaBox().getHeight())
                            .as("%s p%d height", e.file(), i).isEqualTo((float) spec.height());
                    assertThat(page.getRotation())
                            .as("%s p%d rotation", e.file(), i).isEqualTo(spec.rotation());
                }
            }
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
