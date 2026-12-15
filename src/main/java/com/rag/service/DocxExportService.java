package com.rag.service;

import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.FontFactory;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Export ONE draft in 4 formats. Output format follows the template.
 * Copy to: src/main/java/com/rag/service/DocxExportService.java
 *
 * RULE (what you asked):
 *  - No template, or Word/MD template  -> caller chooses: docx | pdf | md | xlsx
 *  - Template uploaded as Excel (.xlsx / .xls) -> output is ALWAYS Excel (.xlsx),
 *    even if caller asked for docx/pdf. Excel template = Excel output.
 *  - Caller asks for xlsx with no Excel template -> fresh workbook is built
 *    from the Markdown (Section | Content sheet + one sheet per Markdown table).
 *
 * PDF needs ONE new dep in pom.xml (see bottom of this file):
 *   com.github.librepdf : openpdf : 1.3.30
 * DOCX / XLSX / MD need only POI, which you already have.
 */
@Service
public class DocxExportService {

    private static final Logger log = LoggerFactory.getLogger(DocxExportService.class);
    private static final Pattern BOLD = Pattern.compile("\\*\\*([^*]+)\\*\\*");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([^}]+?)\\s*\\}\\}|<<\\s*([^>]+?)\\s*>>|\\[\\s*(TODO|INSERT|FILL|XXX)[^\\]]*\\]");

    public enum ExportFormat { DOCX, PDF, MD, XLSX }

    public record ExportResult(byte[] bytes, String fileName, String contentType) {}

    // ---- Main entry point - Controller calls THIS ----
    public ExportResult export(String markdown, String title, String requestedFormat,
                               TemplateService.TemplateStructure template, byte[] templateBytes) {
        if (markdown == null) markdown = "";
        if (title == null || title.isBlank()) title = "assignment";
        String safeTitle = title.strip().replaceAll("[^a-zA-Z0-9 _\\-]", "").strip();
        if (safeTitle.isEmpty()) safeTitle = "assignment";

        // Excel template wins over requested format.
        boolean excelTemplate = template != null
                && ("xlsx".equalsIgnoreCase(template.fileType()) || "xls".equalsIgnoreCase(template.fileType()));
        ExportFormat fmt;
        if (excelTemplate) {
            fmt = ExportFormat.XLSX;
            log.info("[Export] Template is Excel -> forcing XLSX output (requested={})", requestedFormat);
        } else {
            fmt = parseFormat(requestedFormat);
        }

        return switch (fmt) {
            case PDF -> new ExportResult(toPdf(markdown, title),
                    safeTitle + ".pdf", "application/pdf");
            case MD -> new ExportResult(toMarkdownBytes(markdown),
                    safeTitle + ".md", "text/markdown");
            case XLSX -> new ExportResult(toExcel(markdown, title, template, templateBytes),
                    safeTitle + ".xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            default -> new ExportResult(toDocx(markdown, title),
                    safeTitle + ".docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        };
    }

    public static ExportFormat parseFormat(String s) {
        if (s == null) return ExportFormat.DOCX;
        return switch (s.strip().toLowerCase()) {
            case "pdf" -> ExportFormat.PDF;
            case "md", "markdown", ".md" -> ExportFormat.MD;
            case "xlsx", "xls", "excel" -> ExportFormat.XLSX;
            default -> ExportFormat.DOCX;
        };
    }

    // ---- Backwards-compatible helpers (old controller code still works) ----
    public byte[] toDocx(String markdown, String title) { return buildDocx(markdown, title); }
    public byte[] toMarkdownBytes(String markdown) {
        return (markdown == null ? "" : markdown).getBytes(StandardCharsets.UTF_8);
    }
    public byte[] toPdf(String markdown, String title) { return buildPdf(markdown, title); }
    public byte[] toExcel(String markdown, String title,
                          TemplateService.TemplateStructure template, byte[] templateBytes) {
        return buildExcel(markdown, title, template, templateBytes);
    }

    // ================= DOCX =================
    private byte[] buildDocx(String markdown, String title) {
        try (XWPFDocument doc = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (title != null && !title.isBlank()) {
                XWPFParagraph tp = doc.createParagraph();
                tp.setStyle("Title");
                XWPFRun tr = tp.createRun();
                tr.setText(title.strip());
                tr.setBold(true);
                tr.setFontSize(20);
            }
            List<String> lines = List.of((markdown == null ? "" : markdown).split("\\R"));
            int i = 0;
            while (i < lines.size()) {
                String t = lines.get(i).strip();
                if (t.isEmpty() || t.equals("---") || t.equals("***")) { i++; continue; }
                if (t.startsWith("```")) {
                    StringBuilder code = new StringBuilder();
                    i++;
                    while (i < lines.size() && !lines.get(i).strip().startsWith("```")) { code.append(lines.get(i)).append("\n"); i++; }
                    i++;
                    addDocxParagraph(doc, code.toString(), false, 0);
                    continue;
                }
                if (t.startsWith("|") && t.endsWith("|")) {
                    List<String> tbl = new ArrayList<>();
                    while (i < lines.size() && lines.get(i).strip().startsWith("|")) { tbl.add(lines.get(i).strip()); i++; }
                    addDocxTable(doc, tbl);
                    continue;
                }
                if (t.startsWith("### ")) { addDocxParagraph(doc, t.substring(4), true, 3); i++; continue; }
                if (t.startsWith("## ")) { addDocxParagraph(doc, t.substring(3), true, 2); i++; continue; }
                if (t.startsWith("# ")) { addDocxParagraph(doc, t.substring(2), true, 1); i++; continue; }
                if (t.startsWith("- ") || t.startsWith("* ") || t.startsWith("\u2022 ")) { addDocxParagraph(doc, "\u2022 " + t.substring(2), false, 0); i++; continue; }
                if (t.matches("^\\d+[.)]\\s+.*")) { addDocxParagraph(doc, t, false, 0); i++; continue; }
                addDocxParagraph(doc, t, false, 0);
                i++;
            }
            doc.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            log.error("[Export DOCX] {}", e.getMessage(), e);
            return new byte[0];
        }
    }

    private void addDocxParagraph(XWPFDocument doc, String text, boolean heading, int level) {
        XWPFParagraph p = doc.createParagraph();
        if (heading) p.setStyle("Heading" + level);
        Matcher m = BOLD.matcher(text);
        int last = 0;
        boolean any = false;
        while (m.find()) {
            any = true;
            if (m.start() > last) { XWPFRun r = p.createRun(); r.setText(text.substring(last, m.start())); r.setBold(heading); }
            XWPFRun br = p.createRun(); br.setText(m.group(1)); br.setBold(true);
            last = m.end();
        }
        if (!any) { XWPFRun r = p.createRun(); r.setText(text); r.setBold(heading); return; }
        if (last < text.length()) { XWPFRun r = p.createRun(); r.setText(text.substring(last)); r.setBold(heading); }
    }

    private void addDocxTable(XWPFDocument doc, List<String> lines) {
        List<List<String>> rows = new ArrayList<>();
        for (String line : lines) {
            String inner = line.strip();
            if (inner.startsWith("|")) inner = inner.substring(1);
            if (inner.endsWith("|")) inner = inner.substring(0, inner.length() - 1);
            String[] cells = inner.split("\\|", -1);
            List<String> row = new ArrayList<>();
            for (String c : cells) row.add(c.strip().replaceAll("^\\*\\*|\\*\\*$", ""));
            if (String.join("", row).replace("-", "").replace(":", "").replace(" ", "").isEmpty()) continue;
            rows.add(row);
        }
        if (rows.isEmpty()) return;
        XWPFTable table = doc.createTable(rows.size(), rows.get(0).size());
        table.setStyleID("TableGrid");
        for (int r = 0; r < rows.size(); r++) {
            XWPFTableRow row = table.getRow(r);
            for (int c = 0; c < rows.get(r).size() && c < row.getTableCells().size(); c++) {
                XWPFTableCell cell = row.getCell(c);
                cell.setText("");
                XWPFRun run = cell.getParagraphs().get(0).createRun();
                run.setText(rows.get(r).get(c));
                run.setBold(r == 0);
            }
        }
    }

    // ================= PDF (OpenPDF) =================
    private byte[] buildPdf(String markdown, String title) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Document doc = new Document(PageSize.A4, 50, 50, 50, 50);
            PdfWriter.getInstance(doc, out);
            doc.open();
            if (title != null && !title.isBlank()) {
                Paragraph tp = new Paragraph(title.strip(),
                        FontFactory.getFont(FontFactory.HELVETICA_BOLD, 18));
                tp.setAlignment(Element.ALIGN_LEFT);
                tp.setSpacingAfter(14);
                doc.add(tp);
            }
            List<String> lines = List.of((markdown == null ? "" : markdown).split("\\R"));
            int i = 0;
            while (i < lines.size()) {
                String t = lines.get(i).strip();
                if (t.isEmpty() || t.equals("---") || t.equals("***")) { i++; continue; }
                if (t.startsWith("```")) {
                    StringBuilder code = new StringBuilder();
                    i++;
                    while (i < lines.size() && !lines.get(i).strip().startsWith("```")) { code.append(lines.get(i)).append("\n"); i++; }
                    i++;
                    doc.add(new Paragraph(code.toString(), FontFactory.getFont(FontFactory.COURIER, 9)));
                    continue;
                }
                if (t.startsWith("|") && t.endsWith("|")) {
                    List<String> tbl = new ArrayList<>();
                    while (i < lines.size() && lines.get(i).strip().startsWith("|")) { tbl.add(lines.get(i).strip()); i++; }
                    addPdfTable(doc, tbl);
                    continue;
                }
                if (t.startsWith("### ")) { doc.add(pdfHeading(t.substring(4), 13)); i++; continue; }
                if (t.startsWith("## ")) { doc.add(pdfHeading(t.substring(3), 15)); i++; continue; }
                if (t.startsWith("# ")) { doc.add(pdfHeading(t.substring(2), 17)); i++; continue; }
                if (t.startsWith("- ") || t.startsWith("* ")) { doc.add(pdfPara("\u2022 " + stripMd(t.substring(2)))); i++; continue; }
                doc.add(pdfPara(stripMd(t)));
                i++;
            }
            doc.close();
            return out.toByteArray();
        } catch (Exception e) {
            log.error("[Export PDF] {}", e.getMessage(), e);
            return new byte[0];
        }
    }

    private Paragraph pdfHeading(String text, float size) {
        Paragraph p = new Paragraph(stripMd(text), FontFactory.getFont(FontFactory.HELVETICA_BOLD, size));
        p.setSpacingBefore(10);
        p.setSpacingAfter(4);
        return p;
    }

    private Paragraph pdfPara(String text) {
        Paragraph p = new Paragraph(text, FontFactory.getFont(FontFactory.HELVETICA, 10));
        p.setSpacingAfter(5);
        return p;
    }

    private void addPdfTable(Document doc, List<String> lines) throws Exception {
        List<List<String>> rows = new ArrayList<>();
        for (String line : lines) {
            String inner = line.strip();
            if (inner.startsWith("|")) inner = inner.substring(1);
            if (inner.endsWith("|")) inner = inner.substring(0, inner.length() - 1);
            String[] cells = inner.split("\\|", -1);
            List<String> row = new ArrayList<>();
            for (String c : cells) row.add(stripMd(c.strip()));
            if (String.join("", row).replace("-", "").replace(":", "").replace(" ", "").isEmpty()) continue;
            rows.add(row);
        }
        if (rows.isEmpty()) return;
        PdfPTable table = new PdfPTable(rows.get(0).size());
        table.setWidthPercentage(100);
        table.setSpacingBefore(4);
        table.setSpacingAfter(8);
        for (int r = 0; r < rows.size(); r++) {
            for (String cellText : rows.get(r)) {
                PdfPCell cell = new PdfPCell(new Phrase(cellText,
                        FontFactory.getFont(r == 0 ? FontFactory.HELVETICA_BOLD : FontFactory.HELVETICA, 9)));
                cell.setPadding(4);
                table.addCell(cell);
            }
        }
        doc.add(table);
    }

    // ================= EXCEL =================
    private byte[] buildExcel(String markdown, String title,
                              TemplateService.TemplateStructure template, byte[] templateBytes) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Workbook wb;
            boolean usedTemplate = false;
            if (templateBytes != null && templateBytes.length > 0) {
                try {
                    wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
                    usedTemplate = true;
                } catch (Exception e) {
                    log.warn("[Export XLSX] Template bytes are not a workbook, building fresh: {}", e.getMessage());
                    wb = new XSSFWorkbook();
                }
            } else {
                wb = new XSSFWorkbook();
            }
            if (usedTemplate) {
                fillExcelTemplate(wb, markdown, title);
            } else {
                buildFreshExcel(wb, markdown, title);
            }
            wb.write(out);
            wb.close();
            return out.toByteArray();
        } catch (Exception e) {
            log.error("[Export XLSX] {}", e.getMessage(), e);
            return new byte[0];
        }
    }

    /** Excel template: replace {{Placeholder}} / <<Placeholder>> / [TODO] cells with draft content.
     *  FIX for Kotter template (Assignment 16.3): this template has NO {{}} placeholders.
     *  Its fill targets are EMPTY cells in cols D (Make Your Plans) / E (Set Time-lines)
     *  on rows where col C = an ACTIVITY and col B = a Step. Old code saw replaced==0
     *  and appended the whole draft below row 53 in col A only - so D/E stayed empty
     *  and the user saw "no information". New code: parse the LLM's
     *  Step | Activity | Make Your Plans | Set Time-lines table from the draft and
     *  fill D/E by matching the Activity text.
     */
    private void fillExcelTemplate(Workbook wb, String markdown, String title) {
        Map<String, String> sections = parseSections(markdown);
        String fullPlain = stripMd(markdown);
        int replaced = 0;
        CellStyle wrap = wb.createCellStyle();
        wrap.setWrapText(true);
        wrap.setAlignment(HorizontalAlignment.LEFT);
        wrap.setVerticalAlignment(org.apache.poi.ss.usermodel.VerticalAlignment.TOP);
        for (int s = 0; s < wb.getNumberOfSheets(); s++) {
            Sheet sheet = wb.getSheetAt(s);
            for (Row row : sheet) {
                for (Cell cell : row) {
                    if (cell.getCellType() != CellType.STRING) continue;
                    String val = cell.getStringCellValue();
                    if (val == null || !PLACEHOLDER.matcher(val).find()) continue;
                    String replacement = resolvePlaceholder(val, sections, fullPlain, title);
                    cell.setCellValue(replacement);
                    cell.setCellStyle(wrap);
                    replaced++;
                }
            }
        }
        if (replaced > 0) {
            log.info("[Export XLSX] Filled {} placeholder cells from draft", replaced);
            return;
        }
        // No {{}} placeholders -> try Kotter-style D/E fill (Assignment 16.3 template)
        int filled = fillKotterTemplate(wb, markdown, wrap);
        if (filled > 0) {
            log.info("[Export XLSX] Kotter fill: {} activity rows filled (Make Your Plans / Set Time-lines)", filled);
            return;
        }
        // Last resort: append draft below existing content of first sheet.
        Sheet sheet = wb.getNumberOfSheets() > 0 ? wb.getSheetAt(0) : wb.createSheet("Assignment");
        int r = sheet.getLastRowNum() + 2;
        Row titleRow = sheet.createRow(r++);
        Cell tc = titleRow.createCell(0);
        tc.setCellValue(title == null ? "" : title.strip());
        org.apache.poi.ss.usermodel.Font bold = wb.createFont(); bold.setBold(true); bold.setFontHeightInPoints((short) 14);
        CellStyle boldStyle = wb.createCellStyle(); boldStyle.setFont(bold);
        tc.setCellStyle(boldStyle);
        for (Map.Entry<String, String> e : sections.entrySet()) {
            Row hr = sheet.createRow(r++);
            Cell hc = hr.createCell(0); hc.setCellValue(e.getKey()); hc.setCellStyle(boldStyle);
            Row br = sheet.createRow(r++);
            Cell bc = br.createCell(0); bc.setCellValue(e.getValue()); bc.setCellStyle(wrap);
        }
        sheet.setColumnWidth(0, 120 * 256);
        log.info("[Export XLSX] No placeholders and no Kotter table matched - appended {} sections to first sheet", sections.size());
    }

    /** Fill D/E for Kotter template. Returns # of activity rows filled. */
    private int fillKotterTemplate(Workbook wb, String markdown, CellStyle wrap) {
        // Parse every Markdown table row with >=4 cells: Step | Activity | Plan | Timeline
        Map<String, String[]> byActivity = new java.util.LinkedHashMap<>();
        for (String line : (markdown == null ? "" : markdown).split("\\R")) {
            String t = line.strip();
            if (!t.startsWith("|") || !t.endsWith("|")) continue;
            String inner = t.substring(1, t.length() - 1);
            String[] cells = inner.split("\\|", -1);
            if (cells.length < 4) continue;
            String activity = stripMd(cells[1].trim());
            String plan = stripMd(cells[2].trim());
            String timeline = stripMd(cells[3].trim());
            if (activity.isEmpty() || activity.equalsIgnoreCase("Activity") || activity.equalsIgnoreCase("Activities")) continue;
            if (activity.replaceAll("[-: ]", "").isEmpty()) continue; // separator row |---|---|
            if (plan.isEmpty() && timeline.isEmpty()) continue;
            byActivity.put(normalizeActivity(activity), new String[]{plan, timeline});
        }
        if (byActivity.isEmpty()) return 0;
        int filled = 0;
        for (int s = 0; s < wb.getNumberOfSheets(); s++) {
            Sheet sheet = wb.getSheetAt(s);
            for (Row row : sheet) {
                Cell actCell = row.getCell(2); // col C = ACTIVITIES
                if (actCell == null || actCell.getCellType() != CellType.STRING) continue;
                String activity = actCell.getStringCellValue();
                if (activity == null || activity.isBlank()) continue;
                if (activity.strip().equalsIgnoreCase("ACTIVITIES")) continue;
                String[] planTimeline = byActivity.get(normalizeActivity(activity));
                if (planTimeline == null) {
                    // Fuzzy: match on first 40 chars (LLM may paraphrase slightly)
                    for (var e : byActivity.entrySet()) {
                        if (normalizeActivity(activity).length() > 20 && e.getKey().startsWith(normalizeActivity(activity).substring(0, Math.min(40, normalizeActivity(activity).length())))) { planTimeline = e.getValue(); break; }
                        if (e.getKey().length() > 20 && normalizeActivity(activity).startsWith(e.getKey().substring(0, Math.min(40, e.getKey().length())))) { planTimeline = e.getValue(); break; }
                    }
                }
                if (planTimeline == null) continue;
                Cell d = row.getCell(3); if (d == null) d = row.createCell(3);
                Cell e = row.getCell(4); if (e == null) e = row.createCell(4);
                if (planTimeline[0] != null && !planTimeline[0].isBlank()) { d.setCellValue(planTimeline[0]); d.setCellStyle(wrap); }
                if (planTimeline[1] != null && !planTimeline[1].isBlank()) { e.setCellValue(planTimeline[1]); e.setCellStyle(wrap); }
                filled++;
            }
            // Widen D/E so filled text is readable
            try { sheet.setColumnWidth(3, 90 * 256); sheet.setColumnWidth(4, 30 * 256); } catch (Exception ignored) {}
        }
        return filled;
    }

    private static String normalizeActivity(String s) {
        if (s == null) return "";
        return s.toLowerCase().replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").strip();
    }

    /** Fresh workbook: Sheet "Assignment" = Section | Content, plus one sheet per Markdown table. */
    private void buildFreshExcel(Workbook wb, String markdown, String title) {
        Map<String, String> sections = parseSections(markdown);
        Sheet sheet = wb.createSheet("Assignment");
        org.apache.poi.ss.usermodel.Font bold = wb.createFont(); bold.setBold(true); bold.setFontHeightInPoints((short) 11);
        org.apache.poi.ss.usermodel.Font titleFont = wb.createFont(); titleFont.setBold(true); titleFont.setFontHeightInPoints((short) 14);
        CellStyle boldStyle = wb.createCellStyle(); boldStyle.setFont(bold);
        boldStyle.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        boldStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        CellStyle titleStyle = wb.createCellStyle(); titleStyle.setFont(titleFont);
        CellStyle wrap = wb.createCellStyle(); wrap.setWrapText(true);
        Row tr = sheet.createRow(0);
        Cell tc = tr.createCell(0); tc.setCellValue(title == null ? "" : title.strip()); tc.setCellStyle(titleStyle);
        Row hr = sheet.createRow(1);
        Cell c0 = hr.createCell(0); c0.setCellValue("Section"); c0.setCellStyle(boldStyle);
        Cell c1 = hr.createCell(1); c1.setCellValue("Content"); c1.setCellStyle(boldStyle);
        int r = 2;
        for (Map.Entry<String, String> e : sections.entrySet()) {
            Row row = sheet.createRow(r++);
            Cell sc = row.createCell(0); sc.setCellValue(e.getKey()); sc.setCellStyle(boldStyle);
            Cell bc = row.createCell(1); bc.setCellValue(e.getValue()); bc.setCellStyle(wrap);
        }
        sheet.setColumnWidth(0, 35 * 256);
        sheet.setColumnWidth(1, 110 * 256);

        // One sheet per Markdown table: | a | b | ...
        List<List<List<String>>> tables = parseMarkdownTables(markdown);
        for (int t = 0; t < tables.size(); t++) {
            Sheet ts = wb.createSheet("Table " + (t + 1));
            List<List<String>> rows = tables.get(t);
            for (int ri = 0; ri < rows.size(); ri++) {
                Row row = ts.createRow(ri);
                for (int ci = 0; ci < rows.get(ri).size(); ci++) {
                    Cell cell = row.createCell(ci);
                    cell.setCellValue(rows.get(ri).get(ci));
                    if (ri == 0) cell.setCellStyle(boldStyle);
                }
            }
            for (int ci = 0; ci < rows.get(0).size(); ci++) ts.setColumnWidth(ci, 35 * 256);
        }
    }

    // ================= Markdown helpers =================
    /** Heading -> body text. Lines before first heading go under "Assignment". */
    private Map<String, String> parseSections(String markdown) {
        Map<String, String> out = new LinkedHashMap<>();
        String current = "Assignment";
        StringBuilder buf = new StringBuilder();
        for (String line : (markdown == null ? "" : markdown).split("\\R")) {
            String t = line.strip();
            if (t.startsWith("# ")) { flushSection(out, current, buf); current = t.substring(2).strip(); continue; }
            if (t.startsWith("## ")) { flushSection(out, current, buf); current = t.substring(3).strip(); continue; }
            if (t.startsWith("### ")) { flushSection(out, current, buf); current = t.substring(4).strip(); continue; }
            buf.append(stripMd(line)).append("\n");
        }
        flushSection(out, current, buf);
        return out;
    }

    private void flushSection(Map<String, String> out, String heading, StringBuilder buf) {
        String body = buf.toString().strip();
        if (!body.isEmpty()) out.merge(heading, body, (a, b) -> a + "\n\n" + b);
        buf.setLength(0);
    }

    private List<List<List<String>>> parseMarkdownTables(String markdown) {
        List<List<List<String>>> tables = new ArrayList<>();
        List<String> lines = List.of((markdown == null ? "" : markdown).split("\\R"));
        int i = 0;
        while (i < lines.size()) {
            String t = lines.get(i).strip();
            if (t.startsWith("|") && t.endsWith("|")) {
                List<List<String>> rows = new ArrayList<>();
                while (i < lines.size() && lines.get(i).strip().startsWith("|")) {
                    String inner = lines.get(i).strip();
                    if (inner.startsWith("|")) inner = inner.substring(1);
                    if (inner.endsWith("|")) inner = inner.substring(0, inner.length() - 1);
                    String[] cells = inner.split("\\|", -1);
                    List<String> row = new ArrayList<>();
                    for (String c : cells) row.add(stripMd(c.strip()));
                    if (String.join("", row).replace("-", "").replace(":", "").replace(" ", "").isEmpty()) { i++; continue; }
                    rows.add(row);
                    i++;
                }
                if (!rows.isEmpty()) tables.add(rows);
            } else i++;
        }
        return tables;
    }

    /** Match a {{Placeholder}} to a draft section. Falls back to full text. */
    private String resolvePlaceholder(String cellText, Map<String, String> sections, String fullPlain, String title) {
        Matcher m = PLACEHOLDER.matcher(cellText);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String name = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : m.group(3));
            String key = name == null ? "" : name.strip();
            String low = key.toLowerCase();
            String replacement;
            if (low.contains("title") || low.equals("topic") || low.equals("assignment title")) replacement = title == null ? "" : title.strip();
            else if (low.contains("content") || low.contains("answer") || low.contains("assignment") || low.contains("body") || low.equals("text")) replacement = fullPlain;
            else {
                replacement = null;
                for (Map.Entry<String, String> e : sections.entrySet()) {
                    if (e.getKey().equalsIgnoreCase(key) || e.getKey().toLowerCase().contains(low) || low.contains(e.getKey().toLowerCase())) {
                        replacement = e.getValue(); break;
                    }
                }
                if (replacement == null) replacement = fullPlain; // unknown placeholder -> whole draft, never empty
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String stripMd(String s) {
        if (s == null) return "";
        return s.replaceAll("\\*\\*([^*]+)\\*\\*", "$1")
                .replaceAll("__([^_]+)__", "$1")
                .replaceAll("`([^`]+)`", "$1")
                .replaceAll("^#{1,6}\\s+", "")
                .strip();
    }
}

/*
 * ADD TO pom.xml <dependencies> - needed ONLY for PDF export:
 *
 * <dependency>
 *     <groupId>com.github.librepdf</groupId>
 *     <artifactId>openpdf</artifactId>
 *     <version>1.3.30</version>
 * </dependency>
 *
 * DOCX / XLSX / MD work with the POI deps you already have.
 */
