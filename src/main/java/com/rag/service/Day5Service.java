package com.rag.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;

/**
 * DAY 5 - Agentic RAG
 * Python Day5_final_day5.py equivalent.
 * Collection day-5 (overridable via collectionName(), Day6 overrides to day-6).
 * Router: needs_docs / follow_up / greeting. Memory: last 3 chats.
 * Agent loop: max 5 steps, agent_decide() chooses answer or search again.
 */
@Service
public class Day5Service extends Day4Service {

    private static final Logger log = LoggerFactory.getLogger(Day5Service.class);
    private final ObjectMapper mapper = new ObjectMapper();

    public Day5Service(LlmService llmService, IngestService ingestService, Bm25Service bm25Service, RerankService rerankService) {
        super(llmService, ingestService, bm25Service, rerankService);
    }

    /**
     * FIX 2026-12-15: collection was hardcoded as "day-5" inside askDay5WithMeta().
     * Day6Service extends Day5Service and calls super.askDay5WithMeta(), so Day 6
     * was ALSO searching day-5 (empty after docker down -v) while Sync filled day-6.
     * Result: Merged 0 -> 0, NO_DOCS forever, no matter how many times you resynced day-6.
     * Now overridable: Day5 -> day-5, Day6 -> day-6 (see Day6Service).
     */
    protected String collectionName() {
        return "day-5";
    }

    public Map<String, Object> routerDay5(String question, List<Map<String, Object>> history) {
        String qlow = question.toLowerCase().trim();
        if (List.of("hi", "hello", "hey", "hi there", "thanks", "thank you", "bye", "good morning", "good evening").contains(qlow)) {
            return Map.of("action", "greeting", "reason", "Greeting - no search needed");
        }
        if (history != null && !history.isEmpty()
                && (qlow.startsWith("tell me more") || qlow.startsWith("explain that") || qlow.startsWith("give one example")
                || qlow.startsWith("give an example") || qlow.startsWith("what about that") || qlow.startsWith("explain it"))) {
            return Map.of("action", "follow_up", "reason", "Follow-up - use memory + search");
        }
        StringBuilder histText = new StringBuilder();
        for (Map<String, Object> h : history) {
            String a = String.valueOf(h.getOrDefault("answer", ""));
            histText.append("Q: ").append(h.getOrDefault("question", "")).append("\nA: ")
                    .append(a.substring(0, Math.min(300, a.length()))).append("\n");
        }
        String prompt = "You are a router. Decide if question needs document search.\nHistory:\n" + histText
                + "\nQuestion: " + question
                + "\nReply EXACTLY JSON: {\"action\": \"needs_docs\" or \"follow_up\" or \"greeting\", \"reason\": \"short\"}"
                + "\nIf question refers to previous answer (that, it, more, example), use follow_up. If greeting, use greeting. Else needs_docs.";
        String text = llmService.call(prompt, 200);
        try {
            int start = text.indexOf("{");
            int end = text.lastIndexOf("}") + 1;
            if (start >= 0 && end > start) {
                Map<String, Object> data = mapper.readValue(text.substring(start, end), new TypeReference<>() {});
                if (List.of("needs_docs", "follow_up", "greeting").contains(data.get("action"))) {
                    System.out.println("[Router] " + data.get("action") + " - " + data.get("reason"));
                    return data;
                }
            }
        } catch (Exception e) {
            log.warn("[Router] JSON parse failed: {}", e.getMessage());
        }
        return Map.of("action", "needs_docs", "reason", "Fallback - needs docs");
    }

    public Map<String, Object> agentDecide(String question, int relevantCount, int totalCount, String graderText) {
        String prompt = "You are an agent. You have searched docs.\nQuestion: " + question
                + "\nRelevant: " + relevantCount + "/" + totalCount
                + "\nGrader: " + graderText.substring(0, Math.min(500, graderText.length()))
                + "\nShould you ANSWER now or SEARCH again with a new query?"
                + "\nReply EXACTLY JSON: {\"tool\": \"answer\" or \"search\", \"query\": \"new query if search else empty\"}"
                + "\nUse answer if relevant >= 1. Use search if relevant == 0.";
        String text = llmService.call(prompt, 200);
        try {
            int start = text.indexOf("{");
            int end = text.lastIndexOf("}") + 1;
            if (start >= 0 && end > start) {
                Map<String, Object> data = mapper.readValue(text.substring(start, end), new TypeReference<>() {});
                if (List.of("answer", "search").contains(data.get("tool"))) {
                    System.out.println("[Agent] Decided: " + data.get("tool") + " - " + data.getOrDefault("query", ""));
                    return data;
                }
            }
        } catch (Exception e) {
            log.warn("[Agent] Parse failed: {}", e.getMessage());
        }
        if (relevantCount >= 1) return Map.of("tool", "answer", "query", "");
        return Map.of("tool", "search", "query", generateMissingQuery(question, graderText));
    }

    public Map<String, Object> askDay5WithMeta(String question) {
        long start = System.currentTimeMillis();
        log.info("Q: {}", question);
        List<Map<String, Object>> history = loadHistory(3);
        Map<String, Object> route = routerDay5(question, history);
        System.out.println("\n===== DAY 5 AGENTIC RAG | Route: " + route.get("action") + " =====");
        System.out.println("Q: " + question);

        if ("greeting".equals(route.get("action"))) {
            String ans = "Hi! Ask me anything from your docs. Example: What does your doc say about Alibaba and AI?";
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("timestamp", LocalDateTime.now().toString());
            rec.put("question", question);
            rec.put("answer", ans);
            rec.put("sources", List.of());
            rec.put("relevant_count", 0);
            rec.put("attempts", 0);
            rec.put("route", "greeting");
            rec.put("status", "GREETING");
            saveHistory(rec);
            return rec;
        }

        String collection = collectionName();
        System.out.println("[DB] Using collection: " + collection);
        getStore(collection);

        // Build search queries, with memory for follow-up
        String searchQ;
        List<String> queries;
        if ("follow_up".equals(route.get("action")) && !history.isEmpty()) {
            Map<String, Object> last = history.get(history.size() - 1);
            String lastA = String.valueOf(last.getOrDefault("answer", ""));
            String expanded = "Previous Q: " + last.getOrDefault("question", "") + " Previous A: " + lastA.substring(0, Math.min(500, lastA.length())) + " Follow-up: " + question;
            System.out.println("[Memory] Using last chat as context");
            List<String> rewrites = rewriteQueries(expanded);
            String hyde = hydeDoc(expanded);
            queries = new ArrayList<>();
            queries.add(expanded);
            queries.addAll(rewrites);
            queries.add(hyde);
            searchQ = expanded;
        } else {
            List<String> rewrites = rewriteQueries(question);
            String hyde = hydeDoc(question);
            System.out.println("[Rewrite] " + rewrites);
            System.out.println("[HyDE] " + hyde.substring(0, Math.min(120, hyde.length())) + "...");
            queries = new ArrayList<>();
            queries.add(question);
            queries.addAll(rewrites);
            queries.add(hyde);
            searchQ = question;
        }

        List<Document> relevantDocs = List.of();
        String graderText = "";
        int step = 1;
        for (step = 1; step <= 5; step++) {
            System.out.println("\n--- Agent Step " + step + " | Searching " + queries.size() + " query(s) ---");
            List<Document> all = new ArrayList<>();
            for (String q : queries) {
                all.addAll(retrieveForQuery(collection, q, 15));
            }
            Set<String> seen = new HashSet<>();
            List<Document> uniq = new ArrayList<>();
            for (Document d : all) {
                String k = d.getText().substring(0, Math.min(200, d.getText().length()));
                if (!seen.contains(k)) { seen.add(k); uniq.add(d); }
            }
            System.out.println("Merged: " + all.size() + " -> " + uniq.size() + " unique");
            List<Document> reranked = rerankService.rerank(searchQ, uniq, 5);
            System.out.println("Reranked: " + getSources(reranked));
            GradeResult gr = gradeDocs(searchQ, reranked);
            graderText = gr.graderText();
            relevantDocs = gr.relevant();
            System.out.println("[Grade] Relevant: " + relevantDocs.size() + "/" + reranked.size());
            Map<String, Object> decision = agentDecide(searchQ, relevantDocs.size(), reranked.size(), graderText);
            if ("answer".equals(decision.get("tool"))) {
                System.out.println("[Agent] Enough info - answering");
                break;
            }
            if (step == 5) {
                System.out.println("[Agent] Max steps reached");
                break;
            }
            String newQ = String.valueOf(decision.getOrDefault("query", "")).trim();
            if (newQ.isEmpty()) newQ = generateMissingQuery(searchQ, graderText);
            System.out.println("[Agent] Searching again: " + newQ);
            queries = List.of(newQ);
        }

        String answer;
        String status;
        String check = "";
        if (relevantDocs.isEmpty()) {
            answer = "I don't have this info in your docs.";
            status = "NO_DOCS";
        } else {
            answer = generateAnswer(searchQ, relevantDocs);
            System.out.println("\n[Draft]\n" + answer);
            check = selfCheck(searchQ, answer, relevantDocs);
            System.out.println("[Self-Check] " + check);
            if (check.trim().toUpperCase().startsWith("FIX")) {
                String context = buildContext(relevantDocs);
                String prompt = "Answer ONLY using sources. Cite like [Source 1].\nFix: " + check + ". Only use facts in sources.\nQuestion: " + searchQ + "\nSources:" + context + "\nAnswer:";
                String fixed = llmService.call(prompt, 500);
                if (fixed != null && !fixed.isBlank()) answer = fixed;
            }
            status = "OK";
        }

        double latency = (System.currentTimeMillis() - start) / 1000.0;
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("timestamp", LocalDateTime.now().toString());
        rec.put("question", question);
        rec.put("answer", answer);
        rec.put("sources", getSources(relevantDocs));
        rec.put("relevant_count", relevantDocs.size());
        rec.put("attempts", step);
        rec.put("route", route.get("action"));
        rec.put("status", status);
        rec.put("self_check", check);
        rec.put("latency_sec", Math.round(latency * 100.0) / 100.0);
        saveHistory(rec);
        return rec;
    }

    public String askDay5(String question) {
        return String.valueOf(askDay5WithMeta(question).get("answer"));
    }
}
