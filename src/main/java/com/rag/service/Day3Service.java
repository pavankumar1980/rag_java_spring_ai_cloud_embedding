package com.rag.service;

import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * DAY 3 - Corrective RAG + Self-Correction
 * Python Production-RAG-pipeline-breakdown-Day3.py equivalent.
 * Collection day-3.json. LLM checks docs, auto-rewrite and re-search, not just give up.
 */
@Service
public class Day3Service extends Day2Service {

    public Day3Service(LlmService llmService, IngestService ingestService, Bm25Service bm25Service, RerankService rerankService) {
        super(llmService, ingestService, bm25Service, rerankService);
    }

    public record GradeResult(String graderText, List<Document> relevant) {}

    public List<Document> fallbackGrade(String question, List<Document> docs) {
        Set<String> keywords = new HashSet<>(List.of("alibaba", "china", "ai", "fintech", "artificial", "intelligence", "credit", "data", "business"));
        for (String w : question.toLowerCase().split("\\W+")) if (w.length() > 3) keywords.add(w);
        List<Document> out = new ArrayList<>();
        for (Document d : docs) {
            long hits = keywords.stream().filter(kw -> d.getText().toLowerCase().contains(kw)).count();
            if (hits >= 2) out.add(d);
        }
        return out;
    }

    public GradeResult gradeDocs(String question, List<Document> docs) {
        StringBuilder context = new StringBuilder();
        for (int i = 0; i < docs.size(); i++) {
            context.append("\n--- Doc ").append(i + 1).append(" ---\n")
                    .append(docs.get(i).getText().substring(0, Math.min(1200, docs.get(i).getText().length()))).append("\n");
        }
        String prompt = "Question: " + question + "\nDocuments:" + context
                + "\nFor each doc, output EXACTLY:\nDoc 1: RELEVANT - <reason>\nDoc 2: NOT_RELEVANT - <reason>";
        String text = llmService.call(prompt, 1000);
        if (text == null || text.isBlank()) {
            List<Document> rel = fallbackGrade(question, docs);
            return new GradeResult("FALLBACK: " + rel.size() + " relevant", rel);
        }
        System.out.println("[Grader]\n" + text);
        List<Document> relevant = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) {
            int docNum = i + 1;
            for (String line : text.split("\n")) {
                String ls = line.trim();
                if (ls.startsWith("Doc " + docNum + ":") || ls.startsWith("Doc " + docNum + " ")) {
                    String up = ls.toUpperCase();
                    if (up.contains("NOT_RELEVANT")) {
                        // skip - must check NOT first, because NOT_RELEVANT contains RELEVANT
                    } else if (up.contains("RELEVANT")) {
                        relevant.add(docs.get(i));
                    }
                    break;
                }
            }
        }
        return new GradeResult(text, relevant);
    }

    public String generateMissingQuery(String question, String graderText) {
        String prompt = "Original: " + question + "\nGrader: " + graderText
                + "\nWrite ONE new search query to find missing info. Return ONLY query.";
        String text = llmService.call(prompt, 500);
        if (text == null || text.isBlank()) return question + " Alibaba AI";
        return text.split("\n")[0].trim();
    }

    public String selfCheck(String question, String answer, List<Document> docs) {
        StringBuilder context = new StringBuilder();
        for (int i = 0; i < docs.size(); i++) {
            context.append("\n[Source ").append(i + 1).append("] ")
                    .append(docs.get(i).getText().substring(0, Math.min(1500, docs.get(i).getText().length()))).append("\n");
        }
        String prompt = "Question: " + question + "\nAnswer: " + answer + "\nSources:" + context
                + "\nIs EVERY claim supported? Reply: OK - if yes, else FIX: <what is unsupported>";
        String text = llmService.call(prompt, 500);
        return (text == null || text.isBlank()) ? "OK -" : text;
    }

    public String askDay3(String question) {
        String collection = "day-3";
        getStore(collection);
        String searchQ = question;
        List<Document> relevantDocs = List.of();
        String graderText = "";
        int step = 1;
        for (step = 1; step <= 3; step++) {
            System.out.println("\n--- Attempt " + step + " ---");
            List<Document> uniq = retrieveMulti(collection, searchQ);
            List<Document> reranked = rerankService.rerank(searchQ, uniq, 5);
            System.out.println("Reranked: " + getSources(reranked));
            GradeResult gr = gradeDocs(searchQ, reranked);
            graderText = gr.graderText();
            relevantDocs = gr.relevant();
            System.out.println("[Grade] Relevant: " + relevantDocs.size() + "/" + reranked.size());
            if (!relevantDocs.isEmpty()) break;
            if (step == 3) break;
            searchQ = generateMissingQuery(searchQ, graderText);
            System.out.println("[Corrective] New query: " + searchQ);
        }
        if (relevantDocs.isEmpty()) {
            return "I don't have this info in your docs.";
        }
        String answer = generateAnswer(searchQ, relevantDocs);
        System.out.println("\n[Draft]\n" + answer);
        String check = selfCheck(searchQ, answer, relevantDocs);
        System.out.println("[Self-Check] " + check);
        if (check.trim().toUpperCase().startsWith("FIX")) {
            String extra = "Fix: " + check + ". Only use facts in sources.";
            // Re-generate with extra instruction
            String context = buildContext(relevantDocs);
            String prompt = "Answer ONLY using sources. If not in sources, say 'I don't have this info in your docs.' Cite like [Source 1].\n"
                    + extra + "\nQuestion: " + searchQ + "\nSources:" + context + "\nAnswer:";
            String fixed = llmService.call(prompt, 500);
            if (fixed != null && !fixed.isBlank()) answer = fixed;
        }
        return answer;
    }
}
