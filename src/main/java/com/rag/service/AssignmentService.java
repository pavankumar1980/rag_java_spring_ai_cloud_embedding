package com.rag.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.dto.AssignmentRequest;
import com.rag.dto.RubricCriterion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Core pipeline: Retrieve -> Draft -> Judge -> Refine loop.
 * Copy to: src/main/java/com/rag/service/AssignmentService.java
 *
 * Reuses existing stack, adds nothing to RAG:
 * - Retrieval: IngestService.getOrCreateStore(collection) + RerankService
 * - Draft/Judge/Refine: LlmService (same NVIDIA models)
 * - Template: TemplateService.TemplateStructure
 * - Does NOT ingest outputs back into Chroma.
 * - Async: startJob() returns jobId immediately, UI polls getJob().
 */
@Service
public class AssignmentService {

    private static final Logger log = LoggerFactory.getLogger(AssignmentService.class);

    private final IngestService ingestService;
    private final LlmService llmService;
    private final RerankService rerankService;
    private final TemplateService templateService;
    private final ObjectMapper mapper = new ObjectMapper();

    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    public AssignmentService(IngestService ingestService, LlmService llmService,
                             RerankService rerankService, TemplateService templateService) {
        this.ingestService = ingestService;
        this.llmService = llmService;
        this.rerankService = rerankService;
        this.templateService = templateService;
    }

    public record Job(
            String jobId, String status, String draft, String auditReport,
            double initialScore, double finalScore, double maxScore,
            int iterations, String error, String updatedAt
    ) {}

    public record JudgeResult(double totalScore, double maxScore, List<Map<String, Object>> perCriterion, List<String> gaps) {}

    public String startJob(AssignmentRequest req, List<RubricCriterion> rubric, TemplateService.TemplateStructure template) {
        String jobId = UUID.randomUUID().toString().substring(0, 8);
        jobs.put(jobId, new Job(jobId, "QUEUED", "", "", 0, 0, 0, 0, "", LocalDateTime.now().toString()));
        CompletableFuture.runAsync(() -> runJob(jobId, req, rubric, template));
        return jobId;
    }

    public Job getJob(String jobId) {
        return jobs.get(jobId);
    }

    private void setJob(String jobId, String status, String draft, String audit, double init, double fin, double max, int iter, String err) {
        jobs.put(jobId, new Job(jobId, status, draft, audit, init, fin, max, iter, err, LocalDateTime.now().toString()));
    }

    private void runJob(String jobId, AssignmentRequest req, List<RubricCriterion> rubric, TemplateService.TemplateStructure template) {
        try {
            double maxScore = rubric == null ? 0 : rubric.stream().mapToDouble(c -> c.maxPoints() == null ? 0 : c.maxPoints()).sum();
            if (maxScore <= 0) maxScore = 25;
            double target = (req.targetScore() != null && req.targetScore() > 0) ? req.targetScore() : maxScore;

            setJob(jobId, "RETRIEVING", "", "", 0, 0, maxScore, 0, "");
            String context = retrieveContext(req, req.collectionName());
            if (context.isBlank()) {
                setJob(jobId, "FAILED", "", "", 0, 0, maxScore, 0, "No docs retrieved from collection " + req.collectionName() + ". Check IngestService sync.");
                return;
            }

            setJob(jobId, "DRAFTING", "", "", 0, 0, maxScore, 0, "");
            String draft = draftAssignment(req, rubric, template, context);
            if (draft.isBlank()) {
                setJob(jobId, "FAILED", "", "", 0, 0, maxScore, 0, "LLM returned empty draft. Check NVIDIA API key / model.");
                return;
            }

            setJob(jobId, "JUDGING", draft, "", 0, 0, maxScore, 0, "");
            JudgeResult judge = judgeDraft(draft, rubric, maxScore);
            double initial = judge.totalScore();
            double current = initial;
            int iter = 0;
            List<String> allGaps = new ArrayList<>(judge.gaps());

            while (current < target && iter < req.maxIterations()) {
                iter++;
                setJob(jobId, "REFINING", draft, "", initial, current, maxScore, iter, "");
                draft = refineDraft(draft, judge, rubric, template, context);
                if (draft.isBlank()) break;
                judge = judgeDraft(draft, rubric, maxScore);
                current = judge.totalScore();
                allGaps = judge.gaps();
            }

            String audit = buildAudit(req, rubric, initial, current, maxScore, iter, judge);
            setJob(jobId, "DONE", draft, audit, initial, current, maxScore, iter, "");
        } catch (Exception e) {
            log.error("[Assignment] Job {} failed: {}", jobId, e.getMessage(), e);
            setJob(jobId, "FAILED", "", "", 0, 0, 0, 0, e.getMessage());
        }
    }

    // ---- Retrieval: per-question vector + rerank, deduped ----
    private String retrieveContext(AssignmentRequest req, String collection) {
        VectorStore store = ingestService.getOrCreateStore(collection);
        List<String> queries = new ArrayList<>();
        if (!req.effectivePrompt().isBlank()) queries.add(req.effectivePrompt());
        queries.addAll(req.questions());
        if (queries.isEmpty()) queries.add("ISB Leadership with AI frameworks");
        List<Document> merged = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String q : queries) {
            try {
                List<Document> hits = store.similaritySearch(SearchRequest.builder().query(q).topK(8).build());
                List<Document> ranked = rerankService.rerank(q, hits, 5);
                for (Document d : ranked) {
                    String key = d.getText().substring(0, Math.min(200, d.getText().length()));
                    if (seen.add(key)) merged.add(d);
                    if (merged.size() >= 20) break;
                }
            } catch (Exception e) {
                log.warn("[Assignment] Retrieve failed for query: {}", e.getMessage());
            }
            if (merged.size() >= 20) break;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < merged.size(); i++) {
            Document d = merged.get(i);
            String src = String.valueOf(d.getMetadata().getOrDefault("source", "doc " + (i + 1)));
            sb.append("[Source ").append(i + 1).append(" | ").append(src).append("]\n");
            sb.append(d.getText(), 0, Math.min(1800, d.getText().length())).append("\n\n");
        }
        return sb.toString();
    }

    // ---- Draft ----
    private String draftAssignment(AssignmentRequest req, List<RubricCriterion> rubric, TemplateService.TemplateStructure template, String context) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("You are an Executive Strategy & AI Architecture Assistant for ISB Leadership with AI.\n");
        prompt.append("Write a distinction-grade assignment. C-suite clarity, rigorous frameworks, realistic technical depth.\n");
        prompt.append("RULES (non-negotiable):\n");
        prompt.append("- STRICT ANONYMIZATION: never use real employer / system / client names. Use e.g. 'a Tier-1 Global Commercial Bank'.\n");
        prompt.append("- Ground every claim in the SOURCES below. Cite like [Source N]. Do not invent case facts.\n");
        prompt.append("- Executive formatting: Markdown headings, bold lead-ins, tables where useful, concise analytical prose.\n");
        if (req.wordLimit() != null && req.wordLimit() > 0) prompt.append("- Word limit: about ").append(req.wordLimit()).append(" words. Stay within +-10%.\n");
        if (req.pageLimit() != null && req.pageLimit() > 0) prompt.append("- Page limit: about ").append(req.pageLimit()).append(" pages.\n");
        prompt.append("- End with a separated box titled 'Academic Integrity & AI Usage Disclosure' stating AI was used for structuring/synthesis/editorial refinement, with human strategic authorship and verification.\n");
        prompt.append(templateService.toPromptBlock(template)).append("\n");
        if (rubric != null && !rubric.isEmpty()) {
            prompt.append("RUBRIC - every criterion must reach Exceeds Expectation:\n");
            for (RubricCriterion c : rubric) prompt.append("- ").append(c.criterionName()).append(" (max ").append(c.maxPoints()).append("): Exceeds = ").append(c.exceedsCriteria()).append("\n");
        }
        prompt.append("\nASSIGNMENT:\n").append(req.effectivePrompt()).append("\n");
        if (!req.questions().isEmpty()) {
            prompt.append("QUESTIONS TO ANSWER IN ORDER:\n");
            for (int i = 0; i < req.questions().size(); i++) prompt.append((i + 1)).append(". ").append(req.questions().get(i)).append("\n");
        }
        prompt.append("\nSOURCES:\n").append(context).append("\nASSIGNMENT ANSWER (Markdown):");
        return llmService.call(prompt.toString(), 4000);
    }

    // ---- Judge (LLM-as-Judge) ----
    private JudgeResult judgeDraft(String draft, List<RubricCriterion> rubric, double maxScore) {
        if (rubric == null || rubric.isEmpty()) return new JudgeResult(maxScore, maxScore, List.of(), List.of());
        StringBuilder prompt = new StringBuilder();
        prompt.append("You are a strict ISB rubric judge. Score the draft against EACH rubric criterion.\n");
        prompt.append("Return ONLY JSON: {\"total_score\": number, \"scores\": [{\"criterion\": string, \"score\": number, \"tier\": \"Exceeds Expectation\" or \"Meets Expectation\" or \"Below Expectation\", \"gap\": string, \"evidence\": string}]}.\n");
        prompt.append("Be strict: Exceeds only if the draft fully meets the Exceeds text. Quote evidence as a short phrase from the draft.\n");
        prompt.append("RUBRIC:\n");
        for (RubricCriterion c : rubric) {
            prompt.append("- ").append(c.criterionName()).append(" (max ").append(c.maxPoints()).append(") Exceeds: ").append(c.exceedsCriteria()).append(" | Meets: ").append(c.meetsCriteria()).append(" | Below: ").append(c.belowCriteria()).append("\n");
        }
        prompt.append("\nDRAFT:\n").append(draft.substring(0, Math.min(12000, draft.length()))).append("\nJSON:");
        String raw = llmService.call(prompt.toString(), 2000);
        try {
            String json = raw.strip();
            int s = json.indexOf('{');
            int e = json.lastIndexOf('}') + 1;
            if (s >= 0 && e > s) json = json.substring(s, e);
            JsonNode root = mapper.readTree(json);
            double total = root.path("total_score").asDouble(0);
            List<Map<String, Object>> per = new ArrayList<>();
            List<String> gaps = new ArrayList<>();
            for (JsonNode n : root.path("scores")) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("criterion", n.path("criterion").asText(""));
                m.put("score", n.path("score").asDouble(0));
                m.put("tier", n.path("tier").asText(""));
                m.put("gap", n.path("gap").asText(""));
                m.put("evidence", n.path("evidence").asText(""));
                per.add(m);
                if (!"Exceeds Expectation".equals(n.path("tier").asText(""))) {
                    gaps.add(n.path("criterion").asText("") + ": " + n.path("gap").asText(""));
                }
            }
            if (total <= 0 && !per.isEmpty()) {
                total = per.stream().mapToDouble(x -> ((Number) x.get("score")).doubleValue()).sum();
            }
            return new JudgeResult(total, maxScore, per, gaps);
        } catch (Exception ex) {
            log.warn("[Assignment] Judge parse failed: {}", ex.getMessage());
            return new JudgeResult(0, maxScore, List.of(), List.of("Judge parse failed, draft kept as-is"));
        }
    }

    // ---- Refine ----
    private String refineDraft(String draft, JudgeResult judge, List<RubricCriterion> rubric, TemplateService.TemplateStructure template, String context) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("You are revising an ISB assignment to reach Exceeds Expectation on ALL rubric criteria.\n");
        prompt.append("Fix ONLY the gaps below. Keep what already scores Exceeds. Keep anonymization, word limit, template headings, citations, and the Disclosure box.\n");
        prompt.append("GAPS TO FIX:\n");
        for (String g : judge.gaps()) prompt.append("- ").append(g).append("\n");
        prompt.append("\nCURRENT DRAFT:\n").append(draft.substring(0, Math.min(12000, draft.length())));
        prompt.append("\n\nSOURCES (use if you need new facts, cite them):\n").append(context.substring(0, Math.min(6000, context.length())));
        prompt.append("\nREVISED ASSIGNMENT (full Markdown, not just the fixes):");
        String out = llmService.call(prompt.toString(), 4000);
        return (out == null || out.isBlank()) ? draft : out;
    }

    private String buildAudit(AssignmentRequest req, List<RubricCriterion> rubric, double initial, double fin, double max, int iter, JudgeResult lastJudge) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Rubric Audit Report\n\n");
        sb.append("- Assignment: ").append(req.effectivePrompt().length() > 200 ? req.effectivePrompt().substring(0, 200) + "..." : req.effectivePrompt()).append("\n");
        sb.append("- Initial score: ").append(initial).append(" / ").append(max).append("\n");
        sb.append("- Final score: ").append(fin).append(" / ").append(max).append("\n");
        sb.append("- Target: ").append(req.targetScore() != null && req.targetScore() > 0 ? req.targetScore() : max).append(" / ").append(max).append(" (").append(req.targetTier()).append(")\n");
        sb.append("- Refine iterations: ").append(iter).append(" / ").append(req.maxIterations()).append("\n\n");
        sb.append("## Per-criterion (final judge)\n\n");
        sb.append("| Criterion | Score | Tier | Gap | Evidence |\n|---|---|---|---|---|\n");
        for (Map<String, Object> m : lastJudge.perCriterion()) {
            sb.append("| ").append(m.get("criterion")).append(" | ").append(m.get("score")).append(" | ").append(m.get("tier")).append(" | ").append(String.valueOf(m.get("gap")).replace("\n", " ")).append(" | ").append(String.valueOf(m.get("evidence")).replace("\n", " ")).append(" |\n");
        }
        sb.append("\n## Gaps remaining\n\n");
        if (lastJudge.gaps().isEmpty()) sb.append("None - all criteria at Exceeds Expectation.\n");
        else for (String g : lastJudge.gaps()) sb.append("- ").append(g).append("\n");
        return sb.toString();
    }
}
