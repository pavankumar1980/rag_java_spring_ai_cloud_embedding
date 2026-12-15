package com.rag.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.dto.AssignmentRequest;
import com.rag.dto.RubricCriterion;
import com.rag.service.AssignmentService;
import com.rag.service.DocxExportService;
import com.rag.service.RubricService;
import com.rag.service.TemplateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Assignment pipeline APIs - backend File 7 of 7.
 * Copy to: src/main/java/com/rag/controller/AssignmentController.java
 *
 * Flow (UI calls in this order):
 *  1. POST /api/assignment/rubric-image  (or /rubric-json) -> rubric criteria
 *  2. POST /api/assignment/template-preview (optional) -> headings / placeholders / isExcel
 *  3. POST /api/assignment/start (multipart) -> { jobId, status, effectiveFormat }
 *  4. GET  /api/assignment/status/{jobId}  (poll every 3s) -> status + scores
 *  5. GET  /api/assignment/draft/{jobId} -> draft markdown for preview
 *  6. GET  /api/assignment/download/{jobId}?format=docx|pdf|md|xlsx -> file download
 *  7. GET  /api/assignment/audit/{jobId} -> audit report JSON / .md
 *
 * Format rule (enforced here + in DocxExportService):
 *  - Template = .xlsx/.xls -> effectiveFormat is ALWAYS xlsx, whatever ?format= says.
 *  - Otherwise effectiveFormat = ?format= or the format chosen at /start.
 * Template bytes are kept in-memory per job (NOT on disk, NOT ingested into Chroma).
 */
@RestController
@RequestMapping("/api/assignment")
public class AssignmentController {

    private static final Logger log = LoggerFactory.getLogger(AssignmentController.class);

    private final AssignmentService assignmentService;
    private final RubricService rubricService;
    private final TemplateService templateService;
    private final DocxExportService exportService;
    private final ObjectMapper mapper = new ObjectMapper();

    /** Per-job context the Job record in AssignmentService does not hold: template + format + title. */
    private final Map<String, JobContext> contexts = new ConcurrentHashMap<>();

    private record JobContext(
            TemplateService.TemplateStructure template,
            byte[] templateBytes,
            String requestedFormat,
            String effectiveFormat,
            String title,
            List<RubricCriterion> rubric
    ) {}

    public AssignmentController(AssignmentService assignmentService, RubricService rubricService,
                                TemplateService templateService, DocxExportService exportService) {
        this.assignmentService = assignmentService;
        this.rubricService = rubricService;
        this.templateService = templateService;
        this.exportService = exportService;
    }

    // ---- 1. Rubric ----
    @PostMapping("/rubric-image")
    public ResponseEntity<Map<String, Object>> rubricImage(@RequestParam("file") MultipartFile file) {
        List<RubricCriterion> criteria = rubricService.parseRubricImage(file);
        return ResponseEntity.ok(Map.of(
                "count", criteria.size(),
                "criteria", criteria,
                "hint", criteria.isEmpty() ? "Vision returned nothing - paste rubric JSON via /rubric-json instead." : "OK"));
    }

    @PostMapping("/rubric-json")
    public ResponseEntity<Map<String, Object>> rubricJson(@RequestBody Map<String, Object> body) {
        // Accepts EITHER {"rubricJson": "[{...}]"} OR {"criteria": [{...}]} OR a raw JSON array body.
        String raw = null;
        if (body.containsKey("rubricJson")) raw = String.valueOf(body.get("rubricJson"));
        else if (body.containsKey("rubric_json")) raw = String.valueOf(body.get("rubric_json"));
        List<RubricCriterion> criteria;
        if (raw != null) {
            criteria = rubricService.parseRubricJson(raw);
        } else if (body.containsKey("criteria")) {
            try {
                String json = mapper.writeValueAsString(body.get("criteria"));
                criteria = rubricService.parseRubricJson(json);
            } catch (Exception e) {
                criteria = List.of();
            }
        } else {
            criteria = List.of();
        }
        return ResponseEntity.ok(Map.of("count", criteria.size(), "criteria", criteria));
    }

    // ---- 2. Template preview (before starting a job) ----
    @PostMapping("/template-preview")
    public ResponseEntity<Map<String, Object>> templatePreview(@RequestParam("file") MultipartFile file) {
        TemplateService.TemplateStructure t = templateService.parseTemplate(file);
        return ResponseEntity.ok(Map.of(
                "fileType", t.fileType(),
                "isExcel", t.isExcel(),
                "headings", t.headings(),
                "placeholders", t.placeholders(),
                "tableHeaders", t.tableHeaders(),
                "tableCount", t.tableCount(),
                "effectiveFormatIfUsed", t.isExcel() ? "xlsx (forced - Excel template = Excel output)" : "your chosen format"));
    }

    // ---- 3. Start job (multipart: text fields + optional rubricImage + optional templateFile) ----
    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> start(
            @RequestParam(value = "assignmentPrompt", required = false, defaultValue = "") String assignmentPrompt,
            @RequestParam(value = "questions", required = false, defaultValue = "") String questionsRaw,
            @RequestParam(value = "wordLimit", required = false, defaultValue = "0") Integer wordLimit,
            @RequestParam(value = "pageLimit", required = false, defaultValue = "0") Integer pageLimit,
            @RequestParam(value = "targetScore", required = false, defaultValue = "0") Double targetScore,
            @RequestParam(value = "targetTier", required = false, defaultValue = "Exceeds Expectation") String targetTier,
            @RequestParam(value = "collectionName", required = false, defaultValue = "day-6") String collectionName,
            @RequestParam(value = "maxIterations", required = false, defaultValue = "3") Integer maxIterations,
            @RequestParam(value = "title", required = false, defaultValue = "") String title,
            @RequestParam(value = "outputFormat", required = false, defaultValue = "docx") String outputFormat,
            @RequestParam(value = "rubricJson", required = false, defaultValue = "") String rubricJson,
            @RequestParam(value = "rubricImage", required = false) MultipartFile rubricImage,
            @RequestParam(value = "templateFile", required = false) MultipartFile templateFile) {

        // Rubric: image wins, else JSON paste, else empty (judge is then skipped, draft still runs).
        List<RubricCriterion> rubric = List.of();
        if (rubricImage != null && !rubricImage.isEmpty()) {
            rubric = rubricService.parseRubricImage(rubricImage);
        } else if (rubricJson != null && !rubricJson.isBlank()) {
            rubric = rubricService.parseRubricJson(rubricJson);
        }

        // Template: parse + keep bytes for the Excel-fill step at download time.
        TemplateService.TemplateStructure template = new TemplateService.TemplateStructure(
                List.of(), List.of(), List.of(), 0, "", "none");
        byte[] templateBytes = null;
        if (templateFile != null && !templateFile.isEmpty()) {
            try {
                templateBytes = templateFile.getBytes();
                template = templateService.parseTemplate(templateFile);
            } catch (Exception e) {
                log.warn("[Assignment] Template read failed: {}", e.getMessage());
            }
        }

        // Effective format: Excel template forces xlsx.
        String effectiveFormat = template.isExcel() ? "xlsx" : DocxExportService.parseFormat(outputFormat).name().toLowerCase();
        if (title == null || title.isBlank()) {
            String base = assignmentPrompt.isBlank() ? "ISB Assignment" : assignmentPrompt.strip();
            title = base.substring(0, Math.min(60, base.length())).replaceAll("[\\r\\n]+", " ").strip();
        }

        AssignmentRequest req = new AssignmentRequest(
                assignmentPrompt, parseQuestions(questionsRaw),
                wordLimit, pageLimit, targetScore, targetTier,
                templateFile != null ? templateFile.getOriginalFilename() : null,
                collectionName, maxIterations);

        String jobId = assignmentService.startJob(req, rubric, template);
        contexts.put(jobId, new JobContext(template, templateBytes, outputFormat, effectiveFormat, title, rubric));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jobId", jobId);
        resp.put("status", "QUEUED");
        resp.put("requestedFormat", outputFormat);
        resp.put("effectiveFormat", effectiveFormat);
        resp.put("templateFileType", template.fileType());
        resp.put("templateIsExcel", template.isExcel());
        if (template.isExcel()) resp.put("note", "Template is Excel, so output will be .xlsx even though you asked for " + outputFormat);
        resp.put("rubricCount", rubric.size());
        return ResponseEntity.ok(resp);
    }

    // ---- 4. Poll status ----
    @GetMapping("/status/{jobId}")
    public ResponseEntity<Map<String, Object>> status(@PathVariable String jobId) {
        AssignmentService.Job job = assignmentService.getJob(jobId);
        if (job == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Unknown jobId: " + jobId));
        JobContext ctx = contexts.get(jobId);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jobId", job.jobId());
        resp.put("status", job.status());
        resp.put("initialScore", job.initialScore());
        resp.put("finalScore", job.finalScore());
        resp.put("maxScore", job.maxScore());
        resp.put("iterations", job.iterations());
        resp.put("error", job.error());
        resp.put("updatedAt", job.updatedAt());
        resp.put("effectiveFormat", ctx == null ? "docx" : ctx.effectiveFormat());
        resp.put("hasDraft", job.draft() != null && !job.draft().isBlank());
        resp.put("hasAudit", job.auditReport() != null && !job.auditReport().isBlank());
        return ResponseEntity.ok(resp);
    }

    // ---- 5. Draft preview (Markdown) for UI ----
    @GetMapping("/draft/{jobId}")
    public ResponseEntity<Map<String, Object>> draft(@PathVariable String jobId) {
        AssignmentService.Job job = assignmentService.getJob(jobId);
        if (job == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Unknown jobId: " + jobId));
        if (job.draft() == null || job.draft().isBlank()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "Draft not ready yet. Status: " + job.status()));
        }
        return ResponseEntity.ok(Map.of("jobId", jobId, "status", job.status(), "draft", job.draft()));
    }

    // ---- 6. Download: ?format=docx|pdf|md|xlsx (Excel template still forces xlsx) ----
    @GetMapping("/download/{jobId}")
    public ResponseEntity<byte[]> download(@PathVariable String jobId,
                                           @RequestParam(value = "format", required = false) String format) {
        AssignmentService.Job job = assignmentService.getJob(jobId);
        if (job == null) return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(("Unknown jobId: " + jobId).getBytes(StandardCharsets.UTF_8));
        if (!"DONE".equals(job.status())) return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(("Not ready yet. Status: " + job.status() + (job.error().isBlank() ? "" : " - " + job.error()))
                        .getBytes(StandardCharsets.UTF_8));
        JobContext ctx = contexts.get(jobId);
        String title = ctx == null ? "assignment" : ctx.title();
        TemplateService.TemplateStructure template = ctx == null ? null : ctx.template();
        byte[] templateBytes = ctx == null ? null : ctx.templateBytes();
        // If caller passes no format, use the one chosen at /start. Excel template overrides either way.
        String wanted = (format == null || format.isBlank()) ? (ctx == null ? "docx" : ctx.requestedFormat()) : format;
        DocxExportService.ExportResult result = exportService.export(job.draft(), title, wanted, template, templateBytes);
        if (result.bytes() == null || result.bytes().length == 0) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body("Export failed - see server log.".getBytes(StandardCharsets.UTF_8));
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(result.fileName()).build().toString())
                .contentType(MediaType.parseMediaType(result.contentType()))
                .body(result.bytes());
    }

    // ---- 7a. Audit as JSON (for UI panel) ----
    @GetMapping("/audit/{jobId}")
    public ResponseEntity<Map<String, Object>> audit(@PathVariable String jobId) {
        AssignmentService.Job job = assignmentService.getJob(jobId);
        if (job == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Unknown jobId: " + jobId));
        if (job.auditReport() == null || job.auditReport().isBlank()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "Audit not ready yet. Status: " + job.status()));
        }
        return ResponseEntity.ok(Map.of(
                "jobId", jobId,
                "initialScore", job.initialScore(),
                "finalScore", job.finalScore(),
                "maxScore", job.maxScore(),
                "iterations", job.iterations(),
                "auditReport", job.auditReport()));
    }

    // ---- 7b. Audit as .md download ----
    @GetMapping("/audit/{jobId}/download")
    public ResponseEntity<byte[]> auditDownload(@PathVariable String jobId) {
        AssignmentService.Job job = assignmentService.getJob(jobId);
        if (job == null) return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(("Unknown jobId: " + jobId).getBytes(StandardCharsets.UTF_8));
        if (job.auditReport() == null || job.auditReport().isBlank()) return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(("Audit not ready yet. Status: " + job.status()).getBytes(StandardCharsets.UTF_8));
        String fileName = "rubric_audit_" + jobId + ".md";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(fileName).build().toString())
                .contentType(MediaType.parseMediaType("text/markdown"))
                .body(job.auditReport().getBytes(StandardCharsets.UTF_8));
    }

    private List<String> parseQuestions(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        String t = raw.strip();
        try {
            if (t.startsWith("[")) {
                List<String> parsed = mapper.readValue(t, new TypeReference<List<String>>() {});
                List<String> out = new ArrayList<>();
                for (String q : parsed) if (q != null && !q.isBlank()) out.add(q.strip());
                return out;
            }
        } catch (Exception ignored) { /* fall through to newline split */ }
        List<String> out = new ArrayList<>();
        for (String line : t.split("\\R")) if (!line.isBlank()) out.add(line.strip());
        return out;
    }
}
