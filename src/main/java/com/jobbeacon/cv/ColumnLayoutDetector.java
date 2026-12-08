package com.jobbeacon.cv;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

/**
 * Detects a two-column page layout (main column + sidebar) from glyph positions.
 *
 * <p>Glyphs are grouped into rows by baseline; inside a row, gaps narrower than the row height are
 * filled so that a normal sentence covers its whole width. A gutter is a vertical band, in the
 * middle 20–80% of the page, crossed by (almost) no row. Rows that do cross it are only accepted at
 * the top of the page (full-width header: name, contact line); a few stray ones elsewhere (a footer)
 * are tolerated, more means a single-column page with an incidental gap.
 *
 * <p>Coordinates are those of {@link TextPosition#getX()}/{@link TextPosition#getY()} (y grows
 * downward), the same ones {@link org.apache.pdfbox.text.PDFTextStripperByArea} tests regions with.
 */
final class ColumnLayoutDetector {

  /** Gutter at {@code gutterX}; text above {@code headerBottom} (0 if none) is full-width. */
  record ColumnSplit(float gutterX, float headerBottom) {
  }

  record Glyph(float x, float y, float w, float h) {
  }

  private static final int MIN_GLYPHS = 80;
  private static final int MIN_ROWS = 6;
  private static final int MIN_ROWS_PER_COLUMN = 3;
  private static final double SEARCH_FROM = 0.20;
  private static final double SEARCH_TO = 0.80;
  private static final double MIN_GUTTER_RATIO = 0.012;
  private static final float MIN_GUTTER_PT = 6f;
  private static final double MAX_CROSSING_RATIO = 0.25;
  private static final double MIN_COLUMN_GLYPH_SHARE = 0.10;
  private static final double MIN_VERTICAL_OVERLAP = 0.5;
  private static final double MAX_STRAY_RATIO = 0.08;
  private static final int MAX_STRAY_ROWS = 2;

  private ColumnLayoutDetector() {
  }

  static Optional<ColumnSplit> detect(PDDocument document, int pageNumber) throws IOException {
    PDPage page = document.getPage(pageNumber - 1);
    if (page.getRotation() % 360 != 0) {
      return Optional.empty();
    }
    return detect(collectGlyphs(document, pageNumber), page.getCropBox().getWidth());
  }

  static List<Glyph> collectGlyphs(PDDocument document, int pageNumber) throws IOException {
    List<Glyph> glyphs = new ArrayList<>();
    PDFTextStripper collector = new PDFTextStripper() {
      @Override
      protected void processTextPosition(TextPosition text) {
        String unicode = text.getUnicode();
        if (unicode != null && !unicode.isBlank() && text.getWidth() > 0) {
          glyphs.add(new Glyph(text.getX(), text.getY(), text.getWidth(), Math.max(text.getHeight(), 1f)));
        }
      }
    };
    collector.setStartPage(pageNumber);
    collector.setEndPage(pageNumber);
    collector.getText(document);
    return glyphs;
  }

  static Optional<ColumnSplit> detect(List<Glyph> glyphs, float pageWidth) {
    if (glyphs.size() < MIN_GLYPHS || pageWidth <= 0) {
      return Optional.empty();
    }
    List<Row> rows = groupRows(glyphs);
    if (rows.size() < MIN_ROWS) {
      return Optional.empty();
    }

    int bins = (int) Math.ceil(pageWidth) + 1;
    int[] crossings = new int[bins];
    for (Row row : rows) {
      for (float[] span : row.spans) {
        int from = clamp((int) Math.floor(span[0]), bins);
        int to = clamp((int) Math.ceil(span[1]), bins);
        for (int b = from; b <= to; b++) {
          crossings[b]++;
        }
      }
    }

    int maxCrossings = (int) Math.floor(rows.size() * MAX_CROSSING_RATIO);
    float minGutter = (float) Math.max(MIN_GUTTER_PT, pageWidth * MIN_GUTTER_RATIO);
    int searchFrom = (int) (pageWidth * SEARCH_FROM);
    int searchTo = (int) (pageWidth * SEARCH_TO);

    int bestStart = -1;
    int bestEnd = -1;
    int bestPeak = Integer.MAX_VALUE;
    int b = searchFrom;
    while (b <= searchTo) {
      if (crossings[b] > maxCrossings) {
        b++;
        continue;
      }
      int start = b;
      int peak = 0;
      while (b <= searchTo && crossings[b] <= maxCrossings) {
        peak = Math.max(peak, crossings[b]);
        b++;
      }
      int end = b - 1;
      if (end - start + 1 >= minGutter
          && (peak < bestPeak || (peak == bestPeak && end - start > bestEnd - bestStart))) {
        bestStart = start;
        bestEnd = end;
        bestPeak = peak;
      }
    }
    if (bestStart < 0) {
      return Optional.empty();
    }

    // Center on the least crossed bin of the band so the header test uses the cleanest line.
    int gutterBin = bestStart;
    for (int i = bestStart; i <= bestEnd; i++) {
      if (crossings[i] < crossings[gutterBin]
          || (crossings[i] == crossings[gutterBin]
          && Math.abs(i - (bestStart + bestEnd) / 2) < Math.abs(gutterBin - (bestStart + bestEnd) / 2))) {
        gutterBin = i;
      }
    }
    float gutterX = gutterBin + 0.5f;
    return validate(rows, glyphs.size(), gutterX);
  }

  private static Optional<ColumnSplit> validate(List<Row> rows, int glyphCount, float gutterX) {
    List<Row> crossing = new ArrayList<>();
    int leftGlyphs = 0;
    int rightGlyphs = 0;
    int leftRows = 0;
    int rightRows = 0;
    float leftTop = Float.MAX_VALUE;
    float leftBottom = -Float.MAX_VALUE;
    float rightTop = Float.MAX_VALUE;
    float rightBottom = -Float.MAX_VALUE;
    for (Row row : rows) {
      if (row.crosses(gutterX)) {
        crossing.add(row);
        continue;
      }
      int left = 0;
      int right = 0;
      for (Glyph g : row.glyphs) {
        if (g.x() + g.w() / 2 < gutterX) {
          left++;
        } else {
          right++;
        }
      }
      if (left > 0) {
        leftGlyphs += left;
        leftRows++;
        leftTop = Math.min(leftTop, row.baseline);
        leftBottom = Math.max(leftBottom, row.baseline);
      }
      if (right > 0) {
        rightGlyphs += right;
        rightRows++;
        rightTop = Math.min(rightTop, row.baseline);
        rightBottom = Math.max(rightBottom, row.baseline);
      }
    }

    if (leftRows < MIN_ROWS_PER_COLUMN || rightRows < MIN_ROWS_PER_COLUMN
        || leftGlyphs < glyphCount * MIN_COLUMN_GLYPH_SHARE
        || rightGlyphs < glyphCount * MIN_COLUMN_GLYPH_SHARE) {
      return Optional.empty();
    }
    float overlap = Math.min(leftBottom, rightBottom) - Math.max(leftTop, rightTop);
    float shorter = Math.min(leftBottom - leftTop, rightBottom - rightTop);
    if (shorter <= 0 || overlap < shorter * MIN_VERTICAL_OVERLAP) {
      return Optional.empty();
    }

    // Full-width rows above the point where both columns have started form the header.
    float bodyTop = Math.max(leftTop, rightTop);
    Row lastHeader = null;
    int stray = 0;
    for (Row row : crossing) {
      if (row.baseline < bodyTop) {
        if (lastHeader == null || row.baseline > lastHeader.baseline) {
          lastHeader = row;
        }
      } else {
        stray++;
      }
    }
    if (stray > Math.max(MAX_STRAY_ROWS, rows.size() * MAX_STRAY_RATIO)) {
      return Optional.empty();
    }

    float headerBottom = 0f;
    if (lastHeader != null) {
      Row header = lastHeader;
      float next = rows.stream()
          .filter(row -> row.baseline > header.baseline)
          .map(row -> row.baseline)
          .min(Float::compare)
          .orElse(header.baseline + header.height);
      headerBottom = (header.baseline + next) / 2f;
    }
    return Optional.of(new ColumnSplit(gutterX, headerBottom));
  }

  private static List<Row> groupRows(List<Glyph> glyphs) {
    List<Glyph> sorted = new ArrayList<>(glyphs);
    sorted.sort(Comparator.comparingDouble(Glyph::y).thenComparingDouble(Glyph::x));
    List<Row> rows = new ArrayList<>();
    Row current = null;
    for (Glyph glyph : sorted) {
      float tolerance = Math.max(2f, glyph.h() * 0.5f);
      if (current == null || glyph.y() - current.baseline > tolerance) {
        current = new Row(glyph.y());
        rows.add(current);
      }
      current.glyphs.add(glyph);
    }
    rows.forEach(Row::buildSpans);
    return rows;
  }

  private static int clamp(int bin, int bins) {
    return Math.max(0, Math.min(bins - 1, bin));
  }

  private static final class Row {
    private final float baseline;
    private final List<Glyph> glyphs = new ArrayList<>();
    private final List<float[]> spans = new ArrayList<>();
    private float height;

    private Row(float baseline) {
      this.baseline = baseline;
    }

    /** Merges glyph extents, filling gaps narrower than the row height (word spaces). */
    private void buildSpans() {
      glyphs.sort(Comparator.comparingDouble(Glyph::x));
      height = (float) glyphs.stream().mapToDouble(Glyph::h).max().orElse(1);
      float fill = height * 0.8f;
      float[] span = null;
      for (Glyph g : glyphs) {
        float start = g.x();
        float end = g.x() + g.w();
        if (span != null && start - span[1] <= fill) {
          span[1] = Math.max(span[1], end);
        } else {
          span = new float[] {start, end};
          spans.add(span);
        }
      }
    }

    private boolean crosses(float x) {
      for (float[] span : spans) {
        if (span[0] <= x && x <= span[1]) {
          return true;
        }
      }
      return false;
    }
  }
}
