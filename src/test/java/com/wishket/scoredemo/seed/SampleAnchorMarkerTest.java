package com.wishket.scoredemo.seed;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import com.wishket.scoredemo.seed.SampleManifest.Entry;

/**
 * 샘플 PDF의 "anchor=..." 푸터 마커는 실제 워터마크가 놓이는 위치를 표시한다.
 * 마커는 모든 페이지의 시각 푸터에 있어야 하며, 가로 위치는 매니페스트의
 * watermarkAnchor와 일치해야 한다(footer-center→가운데, footer-right→오른쪽).
 */
class SampleAnchorMarkerTest {

    static Stream<Entry> samples() {
        return SampleManifest.load().entries().stream();
    }

    private static byte[] read(String file) {
        try {
            return new PathMatchingResourcePatternResolver()
                    .getResource("classpath:samples/" + file)
                    .getInputStream().readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 페이지의 모든 글리프 위치를 회전 보정 좌표(dirAdj)로 모은다. */
    private static List<TextPosition> positions(PDDocument doc, int page)
            throws IOException {
        class Collector extends PDFTextStripper {
            final List<TextPosition> all = new ArrayList<>();

            Collector() throws IOException { }

            @Override
            protected void processTextPosition(TextPosition tp) {
                all.add(tp);
                super.processTextPosition(tp);
            }
        }
        var stripper = new Collector();
        stripper.setStartPage(page + 1);
        stripper.setEndPage(page + 1);
        stripper.getText(doc);
        return stripper.all;
    }

    /** 위치 목록에서 "anchor=..." 마커의 글리프 구간을 찾는다. */
    private static List<TextPosition> markerGlyphs(List<TextPosition> all,
            String marker) {
        for (int i = 0; i + marker.length() <= all.size(); i++) {
            boolean match = true;
            for (int j = 0; j < marker.length(); j++) {
                if (!String.valueOf(marker.charAt(j))
                        .equals(all.get(i + j).getUnicode())) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return all.subList(i, i + marker.length());
            }
        }
        return List.of();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    void anchorMarkerSitsAtDeclaredVisualAnchor(Entry entry) throws IOException {
        String marker = "anchor=" + entry.watermarkAnchor();
        boolean right = "footer-right".equals(entry.watermarkAnchor());
        try (PDDocument doc = Loader.loadPDF(read(entry.file()))) {
            for (int i = 0; i < doc.getNumberOfPages(); i++) {
                var page = doc.getPage(i);
                var mb = page.getMediaBox();
                int rot = page.getRotation();
                boolean swapped = rot == 90 || rot == 270;
                double vw = swapped ? mb.getHeight() : mb.getWidth();
                double vh = swapped ? mb.getWidth() : mb.getHeight();

                var glyphs = markerGlyphs(positions(doc, i), marker);
                assertThat(glyphs)
                        .as("%s p%d: 시각 푸터에 '%s' 마커 없음",
                                entry.file(), i + 1, marker)
                        .isNotEmpty();

                double cx = glyphs.stream()
                        .mapToDouble(TextPosition::getXDirAdj).average().orElseThrow();
                double top = glyphs.stream()
                        .mapToDouble(TextPosition::getYDirAdj).min().orElseThrow();

                // 마커는 시각 푸터(하단 ~70pt)에 있어야 한다
                assertThat(top)
                        .as("%s p%d: 마커가 시각 푸터 밖(y=%.1f, 페이지 높이 %.1f)",
                                entry.file(), i + 1, top, vh)
                        .isGreaterThan(vh - 70);
                if (right) {
                    assertThat(cx)
                            .as("%s p%d: footer-right 마커가 오른쪽이 아님(cx=%.1f/%.1f)",
                                    entry.file(), i + 1, cx, vw)
                            .isGreaterThan(vw * 0.75);
                } else {
                    assertThat(cx)
                            .as("%s p%d: footer-center 마커가 가운데가 아님(cx=%.1f/%.1f)",
                                    entry.file(), i + 1, cx, vw)
                            .isBetween(vw * 0.4, vw * 0.6);
                }
            }
        }
    }
}
