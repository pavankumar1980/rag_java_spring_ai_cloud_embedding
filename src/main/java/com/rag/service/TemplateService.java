package com.rag.service;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Template parser - .docx / .xlsx / .xls / .md -> headings + placeholders + tables.
 * Copy to: src/main/java/com/rag/service/TemplateService.java
 *
 * Pipeline Step 1d: Optional Template File.
 * If a template is provided, the draft MUST follow its exact headings / tables / placeholders.
 * If no template, AssignmentService uses a default ISB structure.
 * fileType is the signal DocxExportService uses:
 *   "docx" / "md" -> caller chooses docx/pdf/md/xlsx
 *   "xlsx" / "xls" -> output is ALWAYS Excel (DocxExportService forces it)
 * Never throws - returns empty structure on parse failure.
 */
@Service
public class TemplateService {

    private static final Logger log = LoggerFactory.getLogger(TemplateService.class);

    private static final Pattern PLACEHOLDER_CURLY = Pattern.compile("\\{\\{\\s*([^}]+?)\\s*\\}\\}");
    private static final Pattern PLACEHOLDER_ANGLE = Pattern.compile("<<\\s*([^>]+?)\\s*>>");
    private static final Pattern PLACEHOLDER_BRACKET = Pattern.compile("\\[\\s*(TODO|INSERT|FILL|XXX)[^\\]]*\\]");

    /** Parsed template - used by AssignmentService + DocxExportService. */
    public record TemplateStructure(
            List<String> headings,
            List<String> placeholders,
            List<String> tableHeaders,
            int tableCount,
            String rawText,
            String fileType
    ) {
        public boolean isEmpty() {
            return (headings == null || headings.isEmpty()) && (rawText == null || rawText.isBlank());
        }
        public boolean isExcel() {
            return "xlsx".equalsIgnoreCase(fileType) || "xls".equalsIgnoreCase(fileType);
        }
    }

    public TemplateStructure parseTemplate(MultipartFile file) {
        if (file == null || file.isEmpty()) return empty("none");
        try {
            String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().toLowerCase();
            if (name.endsWith(".docx")) return parseDocx(file.getBytes());
            if (name.endsWith(".xlsx") || name.endsWith(".xls")) return parseExcel(file.getBytes());
            if (name.endsWith(".md") || name.endsWith(".markdown") || name.endsWith(".txt")) {
                return parseMarkdown(new String(file.getBytes(), StandardCharsets.UTF_8), "md");
            }
            log.warn("[Template] Unsupported template type: {}", name);
            return empty("unknown");
        } catch (Exception e) {
            log.warn("[Template] Parse failed: {}", e.getMessage());
            return empty("error");
        }
    }

    public TemplateStructure parseDocx(byte[] bytes) {
        List<String> headings = new ArrayList<>();
        List<String> tableHeaders = new ArrayList<>();
        StringBuilder raw = new StringBuilder();
        int tableCount = 0;
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            for (XWPFParagraph para : doc.getParagraphs()) {
                String text = para.getText();
                if (text == null || text.isBlank()) continue;
                raw.append(text).append("\n");
                String style = para.getStyle() == null ? "" : para.getStyle().toLowerCase();
                if (style.contains("heading") || style.contains("title")) {
                    headings.add(text.strip());
                }
            }
            tableCount = doc.getTables().size();
            for (XWPFTable table : doc.getTables()) {
                if (!table.getRows().isEmpty() && !table.getRows().get(0).getTableCells().isEmpty()) {
                    List<String> cells = new ArrayList<>();
                    for (var cell : table.getRows().get(0).getTableCells()) cells.add(cell.getText());
                    tableHeaders.add(String.join(" | ", cells));
                    for (var row : table.getRows()) {
                        List<String> r = new ArrayList<>();
                        for (var cell : row.getTableCells()) r.add(cell.getText());
                        raw.append(String.join(" | ", r)).append("\n");
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[Template] DOCX parse failed: {}", e.getMessage());
            return empty("docx");
        }
        String rawText = raw.toString();
        return new TemplateStructure(headings, extractPlaceholders(rawText), tableHeaders, tableCount, rawText, "docx");
    }

    /** Excel template: sheet names = sections, first row of each sheet = table header, cells = placeholders. */
    public TemplateStructure parseExcel(byte[] bytes) {
        List<String> headings = new ArrayList<>();
        List<String> tableHeaders = new ArrayList<>();
        StringBuilder raw = new StringBuilder();
        int tableCount = 0;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                Sheet sheet = wb.getSheetAt(s);
                headings.add(sheet.getSheetName());
                boolean firstRow = true;
                for (Row row : sheet) {
                    List<String> cells = new ArrayList<>();
                    for (Cell cell : row) {
                        if (cell.getCellType() == CellType.STRING) cells.add(cell.getStringCellValue());
                        else if (cell.getCellType() == CellType.NUMERIC) cells.add(String.valueOf(cell.getNumericCellValue()));
                        else if (cell.getCellType() == CellType.BOOLEAN) cells.add(String.valueOf(cell.getBooleanCellValue()));
                    }
                    if (cells.isEmpty()) continue;
                    raw.append(String.join(" | ", cells)).append("\n");
                    if (firstRow) { tableHeaders.add(sheet.getSheetName() + ": " + String.join(" | ", cells)); firstRow = false; }
                }
                tableCount++;
            }
        } catch (Exception e) {
            log.warn("[Template] Excel parse failed: {}", e.getMessage());
            return empty("xlsx");
        }
        String rawText = raw.toString();
        return new TemplateStructure(headings, extractPlaceholders(rawText), tableHeaders, tableCount, rawText, "xlsx");
    }

    public TemplateStructure parseMarkdown(String text, String fileType) {
        if (text == null) text = "";
        List<String> headings = new ArrayList<>();
        for (String line : text.split("\\R")) {
            String t = line.strip();
            if (t.startsWith("#")) {
                headings.add(t.replaceFirst("^#+\\s*", "").strip());
            }
        }
        return new TemplateStructure(headings, extractPlaceholders(text), List.of(), 0, text, fileType);
    }

    public List<String> extractPlaceholders(String text) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (text == null) return List.of();
        for (Pattern pat : List.of(PLACEHOLDER_CURLY, PLACEHOLDER_ANGLE, PLACEHOLDER_BRACKET)) {
            Matcher m = pat.matcher(text);
            while (m.find()) out.add(m.group(1).strip());
        }
        return new ArrayList<>(out);
    }

    /** Prompt fragment AssignmentService injects so the draft follows the template exactly. */
    public String toPromptBlock(TemplateStructure t) {
        if (t == null || t.isEmpty()) return "No template provided. Use a clear ISB executive structure with headings, tables where useful, and a final Academic Integrity & AI Usage Disclosure box.";
        StringBuilder sb = new StringBuilder();
        if (t.isExcel()) {
            sb.append("An Excel template was uploaded. The template has NO {{}} placeholders - its fill targets are the EMPTY cells under 'Make Your Plans' (col D) and 'Set Time-lines' (col E) on every ACTIVITY row.\n");
            sb.append("FULL TEMPLATE (every Step + every Activity guideline - you MUST cover ALL of them, do not invent new steps):\n");
            sb.append(t.rawText() == null ? "" : t.rawText().substring(0, Math.min(8000, t.rawText().length()))).append("\n");
            sb.append("OUTPUT FORMAT (mandatory, no exceptions):\n");
            sb.append("- Output ONE Markdown table with exactly these 4 columns, one row per Activity in the template, in template order:\n");
            sb.append("  | Step | Activity | Make Your Plans | Set Time-lines |\n");
            sb.append("- Copy each Activity text from the template VERBATIM (same wording) so the exporter can match it.\n");
            sb.append("- 'Make Your Plans' = 1-2 concrete sentences: specific action, owner, and evidence from SOURCES for THAT activity, for a Tier-1 Global Commercial Bank becoming AI-enabled.\n");
            sb.append("- 'Set Time-lines' = a specific window, e.g. 'Week 1-2' or 'Month 1', not 'Ongoing' / 'ASAP'.\n");
            sb.append("- NEVER output '[Table]', 'Here's a thinking process', or any reasoning / meta-text. Output ONLY the table + a short intro + the Disclosure box.\n");
        } else {
            sb.append("Follow this template EXACTLY. Use these headings in this order:\n");
            for (String h : t.headings()) sb.append("- ").append(h).append("\n");
        }
        if (!t.placeholders().isEmpty()) {
            sb.append("Fill every placeholder with real content, do not leave any placeholder empty:\n");
            for (String ph : t.placeholders()) sb.append("- {{").append(ph).append("}}\n");
        }
        if (t.tableCount() > 0) {
            sb.append("Include ").append(t.tableCount()).append(" table(s). Table headers from template:\n");
            for (String th : t.tableHeaders()) sb.append("- ").append(th).append("\n");
        }
        return sb.toString();
    }

    private TemplateStructure empty(String type) {
        return new TemplateStructure(List.of(), List.of(), List.of(), 0, "", type);
    }
}
