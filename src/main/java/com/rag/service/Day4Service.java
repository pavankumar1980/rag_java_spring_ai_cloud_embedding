package com.rag.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.time.LocalDateTime;
import java.util.*;

/**
 * DAY 4 - Production Hardening
 * Python day4.py equivalent: history file, logging, latency, eval-ready, router for greetings.
 * Collection day-4.json. Same DB rule: one vector dir, only collection name changes.
 */
@Service
public class Day4Service extends Day3Service {

    private static final Logger log = LoggerFactory.getLogger(Day4Service.class);
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${rag.chat-history-file:chat_history.json}")
    private String historyFile;

    public Day4Service(LlmService llmService, IngestService ingestService, Bm25Service bm25Service, RerankService rerankService) {
        super(llmService, ingestService, bm25Service, rerankService);
    }

    public List<Map<String, Object>> loadHistory(int n) {
        try {
            File f = new File(historyFile);
            if (!f.exists()) return List.of();
            List<Map<String, Object>> hist = mapper.readValue(f, new TypeReference<>() {});
            if (hist.size() <= n) return hist;
            return hist.subList(hist.size() - n, hist.size());
        } catch (Exception e) {
            log.error("[History] Load failed: {}", e.getMessage());
            return List.of();
        }
    }

    public synchronized void saveHistory(Map<String, Object> record) {
        try {
            List<Map<String, Object>> hist = new ArrayList<>();
            File f = new File(historyFile);
            if (f.exists()) {
                hist = mapper.readValue(f, new TypeReference<>() {});
            }
            hist.add(record);
            mapper.writerWithDefaultPrettyPrinter().writeValue(f, hist);
        } catch (Exception e) {
            log.error("[History] Save failed: {}", e.getMessage());
        }
    }

    public Map<String, Object> router(String question, List<Map<String, Object>> history) {
        String qlow = question.toLowerCase().trim();
        if (List.of("hi", "hello", "hey", "hi there", "thanks", "thank you", "bye", "good morning", "good evening").contains(qlow)) {
            return Map.of("action", "greeting", "reason", "Greeting - no search needed");
        }
        // LLM router for rest
        StringBuilder histText = new StringBuilder();
        for (Map<String, Object> h : history) {
            String a = String.valueOf(h.getOrDefault("answer", ""));
            histText.append("Q: ").append(h.getOrDefault("question", "")).append("\nA: ")
                    .append(a.substring(0, Math.min(300, a.length()))).append("\n");
        }
        String prompt = "You are a router. Decide if question needs document search.\nHistory:\n" + histText
                + "\nQuestion: " + question
                + "\nReply EXACTLY JSON: {\"action\": \"needs_docs\" or \"greeting\", \"reason\": \"short\"}";
        String text = llmService.call(prompt, 200);
        try {
            int start = text.indexOf("{");
            int end = text.lastIndexOf("}") + 1;
            if (start >= 0 && end > start) {
                Map<String, Object> data = mapper.readValue(text.substring(start, end), new TypeReference<>() {});
                if (List.of("needs_docs", "greeting").contains(data.get("action"))) {
                    System.out.println("[Router] " + data.get("action") + " - " + data.get("reason"));
                    return data;
                }
            }
        } catch (Exception e) {
            log.warn("[Router] JSON parse failed: {}", e.getMessage());
        }
        return Map.of("action", "needs_docs", "reason", "Fallback - needs docs");
    }

    public Map<String, Object> askDay4WithMeta(String question) {
        long start = System.currentTimeMillis();
        log.info("Q: {}", question);
        List<Map<String, Object>> history = loadHistory(3);
        Map<String, Object> route = router(question, history);
        System.out.println("\n===== DAY 4 PRODUCTION | Route: " + route.get("action") + " =====");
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

        // Day 3 corrective logic, but with history saving and latency
        String collection = "day-4";
        getStore(collection);
        String searchQ = question;
        List<Document> relevantDocs = List.of();
        String graderText = "";
        int step = 1;
        for (step = 1; step <= 3; step++) {
            System.out.println("\n--- Attempt " + step + " ---");
            List<Document> uniq = retrieveMulti(collection, searchQ);
            List<Document> reranked = rerankService.rerank(searchQ, uniq, 5);
            GradeResult gr = gradeDocs(searchQ, reranked);
            graderText = gr.graderText();
            relevantDocs = gr.relevant();
            System.out.println("[Grade] Relevant: " + relevantDocs.size() + "/" + reranked.size());
            if (!relevantDocs.isEmpty()) break;
            if (step == 3) break;
            searchQ = generateMissingQuery(searchQ, graderText);
        }

        String answer;
        String status;
        if (relevantDocs.isEmpty()) {
            answer = "I don't have this info in your docs.";
            status = "NO_DOCS";
        } else {
            answer = generateAnswer(searchQ, relevantDocs);
            System.out.println("\n[Draft]\n" + answer);
            String check = selfCheck(searchQ, answer, relevantDocs);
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
        rec.put("latency_sec", Math.round(latency * 100.0) / 100.0);
        saveHistory(rec);
        return rec;
    }

    public String askDay4(String question) {
        Map<String, Object> rec = askDay4WithMeta(question);
        return String.valueOf(rec.get("answer"));
    }
}
