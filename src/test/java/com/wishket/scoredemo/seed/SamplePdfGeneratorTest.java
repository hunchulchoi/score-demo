package com.wishket.scoredemo.seed;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 생성기가 유효한 PDF와 manifest를 새로 만들어내는지 검증(커밋 산출물과 무관). */
class SamplePdfGeneratorTest {

    @TempDir
    Path dir;

    @Test
    void generatorProducesValidPdfsAndManifest() throws Exception {
        SamplePdfGenerator.main(new String[]{dir.toString()});

        var manifest = SampleManifest.load();
        // 생성된 manifest도 같은 스키마로 파싱 가능해야 한다
        var generated = tools.jackson.databind.json.JsonMapper.builder().build()
                .readValue(dir.resolve("manifest.json").toFile(),
                        SampleManifest.Entry[].class);
        assertThat(generated).hasSize(manifest.entries().size());

        try (PDDocument mixed = Loader.loadPDF(dir.resolve("mixed-sizes.pdf").toFile())) {
            assertThat(mixed.getNumberOfPages()).isEqualTo(2);
            assertThat(mixed.getPage(0).getMediaBox().getWidth())
                    .isNotEqualTo(mixed.getPage(1).getMediaBox().getWidth());
        }
        try (PDDocument rotated = Loader.loadPDF(dir.resolve("waltz-rotated.pdf").toFile())) {
            assertThat(rotated.getPage(0).getRotation()).isEqualTo(90);
            assertThat(rotated.getPage(1).getRotation()).isEqualTo(180);
        }
        try (PDDocument cover = Loader.loadPDF(dir.resolve("cover-with-image.pdf").toFile())) {
            assertThat(cover.getPage(0).getResources().getXObjectNames()
                    .iterator().hasNext()).isTrue();
        }
    }
}
