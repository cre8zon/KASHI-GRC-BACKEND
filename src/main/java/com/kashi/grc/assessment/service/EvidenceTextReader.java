package com.kashi.grc.assessment.service;

import com.kashi.grc.document.domain.Document;
import com.kashi.grc.document.service.StorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xssf.extractor.XSSFExcelExtractor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * A short, readable excerpt of an evidence file, so the AI review can say
 * whether the evidence actually supports the answer — not just whether a file
 * was attached.
 *
 * Deliberately modest: the first pages of a PDF, the text of a Word file or a
 * spreadsheet, plain text as is. Images and scans are not read (no OCR); the
 * review is told so and says so, rather than guessing from a file name.
 * Large files are skipped by size before anything is downloaded.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvidenceTextReader {

    private static final long MAX_BYTES = 8L * 1024 * 1024;
    private static final int  PDF_PAGES = 5;

    private final StorageService storageService;

    /** What could be read: the text, or a reason it wasn't. */
    public record Excerpt(String text, String note) {
        public boolean read() { return text != null && !text.isBlank(); }
    }

    public Excerpt read(Document doc, int maxChars) {
        if (doc == null || doc.getS3Key() == null) return new Excerpt(null, "file not available");
        String name = doc.getFileName() == null ? "" : doc.getFileName().toLowerCase(Locale.ROOT);
        String mime = doc.getMimeType() == null ? "" : doc.getMimeType().toLowerCase(Locale.ROOT);
        Long size = doc.getContentLength() != null ? doc.getContentLength() : doc.getFileSize();
        if (size != null && size > MAX_BYTES) return new Excerpt(null, "file too large to read");
        if (mime.startsWith("image/")) return new Excerpt(null, "image — not read");

        try {
            String text;
            if (mime.contains("pdf") || name.endsWith(".pdf")) {
                byte[] bytes = storageService.streamFileBytes(doc.getS3Key());
                try (PDDocument pdf = Loader.loadPDF(bytes)) {
                    PDFTextStripper s = new PDFTextStripper();
                    s.setStartPage(1);
                    s.setEndPage(Math.min(PDF_PAGES, pdf.getNumberOfPages()));
                    text = s.getText(pdf);
                }
                if (text == null || text.isBlank()) return new Excerpt(null, "PDF has no text layer (a scan?) — not read");
            } else if (name.endsWith(".docx") || mime.contains("wordprocessingml")) {
                byte[] bytes = storageService.streamFileBytes(doc.getS3Key());
                try (XWPFDocument d = new XWPFDocument(new ByteArrayInputStream(bytes));
                     XWPFWordExtractor x = new XWPFWordExtractor(d)) {
                    text = x.getText();
                }
            } else if (name.endsWith(".xlsx") || mime.contains("spreadsheetml")) {
                byte[] bytes = storageService.streamFileBytes(doc.getS3Key());
                try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes));
                     XSSFExcelExtractor x = new XSSFExcelExtractor(wb)) {
                    x.setIncludeSheetNames(true);
                    text = x.getText();
                }
            } else if (mime.startsWith("text/") || name.endsWith(".txt") || name.endsWith(".csv")
                    || name.endsWith(".md") || name.endsWith(".json") || name.endsWith(".log")) {
                text = new String(storageService.streamFileBytes(doc.getS3Key()), StandardCharsets.UTF_8);
            } else {
                return new Excerpt(null, "file type not read");
            }
            String clean = text.replaceAll("[\\t\\x0B\\f\\r]+", " ").replaceAll(" {2,}", " ").replaceAll("\\n{3,}", "\n\n").trim();
            if (clean.length() > maxChars) clean = clean.substring(0, maxChars) + " …";
            return new Excerpt(clean, null);
        } catch (Exception e) {
            log.warn("[AI-REVIEW] could not read evidence docId={} ({}): {}", doc.getId(), name, e.getMessage());
            return new Excerpt(null, "could not be read");
        }
    }
}
