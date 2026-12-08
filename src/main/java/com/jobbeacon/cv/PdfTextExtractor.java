package com.jobbeacon.cv;

import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.PDFTextStripperByArea;
import org.springframework.stereotype.Component;

/**
 * Extracts the native text of a PDF page by page. A page laid out in two columns (see
 * {@link ColumnLayoutDetector}) is read as header, then the whole left column, then the whole right
 * column, instead of line by line across both columns; other pages are read sorted by position.
 */
@Slf4j
@Component
public class PdfTextExtractor {

  private static final float FAR = 100_000f;

  public PdfText extract(PDDocument document) throws IOException {
    int pageCount = document.getNumberOfPages();
    int[] charsPerPage = new int[pageCount];
    StringBuilder fullText = new StringBuilder();
    PDFTextStripper stripper = new PDFTextStripper();
    stripper.setSortByPosition(true);
    for (int page = 1; page <= pageCount; page++) {
      stripper.setStartPage(page);
      stripper.setEndPage(page);
      String pageText = readPage(document, page, stripper);
      charsPerPage[page - 1] = countNonWhitespace(pageText);
      fullText.append(pageText);
    }
    return new PdfText(fullText.toString(), charsPerPage, pageCount);
  }

  private static String readPage(PDDocument document, int page, PDFTextStripper stripper) throws IOException {
    Optional<ColumnLayoutDetector.ColumnSplit> split;
    try {
      split = ColumnLayoutDetector.detect(document, page);
    } catch (IOException | RuntimeException e) {
      log.warn("(readPage) page: {}, stage: column_detect, status: failed, error: {}", page,
          e.getClass().getSimpleName());
      split = Optional.empty();
    }
    if (split.isEmpty()) {
      return stripper.getText(document);
    }
    ColumnLayoutDetector.ColumnSplit columns = split.get();
    log.debug("(readPage) page: {}, layout: two_columns, gutterX: {}, headerBottom: {}", page,
        columns.gutterX(), columns.headerBottom());
    return readColumns(document.getPage(page - 1), columns);
  }

  private static String readColumns(PDPage page, ColumnLayoutDetector.ColumnSplit columns) throws IOException {
    float top = columns.headerBottom();
    float gutter = columns.gutterX();
    PDFTextStripperByArea areas = new PDFTextStripperByArea();
    areas.setSortByPosition(true);
    if (top > 0) {
      areas.addRegion("header", new Rectangle2D.Float(-FAR, -FAR, 2 * FAR, FAR + top));
    }
    areas.addRegion("left", new Rectangle2D.Float(-FAR, top, FAR + gutter, FAR));
    areas.addRegion("right", new Rectangle2D.Float(gutter, top, FAR, FAR));
    areas.extractRegions(page);

    StringBuilder text = new StringBuilder();
    for (String region : areas.getRegions()) {
      String part = areas.getTextForRegion(region);
      if (part != null && !part.isBlank()) {
        text.append(part.strip()).append(System.lineSeparator()).append(System.lineSeparator());
      }
    }
    return text.toString();
  }

  private static int countNonWhitespace(String text) {
    int count = 0;
    for (int i = 0; i < text.length(); i++) {
      if (!Character.isWhitespace(text.charAt(i))) {
        count++;
      }
    }
    return count;
  }
}
