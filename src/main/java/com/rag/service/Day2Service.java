package com.rag.service;

import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * DAY 2 - Query Rewrite + HyDE
 * Python day2.py equivalent.
 * Collection day-2.json. Retrieve 4 times: original + 2 rewrites + HyDE, merge ~80 -> ~50 unique, rerank top 5.
 */
@Service
public class Day2Service extends Day1Service {

    public Day2Service(LlmService llmService, IngestService ingestService, Bm25Service bm25Service, RerankService rerankService) {
        super(llmService, ingestService, bm25Service, rerankService);
    }

    public List<String> rewriteQueries(String question) {
        String prompt = "Rewrite this question into 2 different search queries.\n"
                + "Question: " + question + "\nReturn ONLY 2 lines, no numbers, no explanation.";
        String text = llmService.call(prompt, 500);
        if (text == null || text.isBlank()) {
            return List.of("China AI developments and achievements", "Alibaba artificial intelligence research");
        }
        List<String> out = new ArrayList<>();
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (!t.isEmpty()) out.add(t);
            if (out.size() >= 2) break;
        }
        return out;
    }

    public String hydeDoc(String question) {
        String prompt = "Write a 3-4 sentence textbook paragraph that would answer this question.\n"
                + "Question: " + question + "\nReturn ONLY the paragraph.";
        String text = llmService.call(prompt, 500);
        return (text == null || text.isBlank()) ? question : text;
    }

    public List<Document> retrieveMulti(String collection, String question) {
        List<String> rewrites = rewriteQueries(question);
        String hyde = hydeDoc(question);
        System.out.println("[Rewrite] " + rewrites);
        System.out.println("[HyDE] " + hyde.substring(0, Math.min(120, hyde.length())) + "...");
        List<String> queries = new ArrayList<>();
        queries.add(question);
        queries.addAll(rewrites);
        queries.add(hyde);

        List<Document> all = new ArrayList<>();
        for (String q : queries) {
            all.addAll(retrieveForQuery(collection, q, 15));
        }
        Set<String> seen = new HashSet<>();
        List<Document> uniq = new ArrayList<>();
        for (Document d : all) {
            String k = d.getText().substring(0, Math.min(200, d.getText().length()));
            if (!seen.contains(k)) {
                seen.add(k);
                uniq.add(d);
            }
        }
        System.out.println("Merged: " + all.size() + " -> " + uniq.size() + " unique");
        return uniq;
    }

    public String askDay2(String question) {
        String collection = "day-2";
        getStore(collection);
        List<Document> uniq = retrieveMulti(collection, question);
        List<Document> reranked = rerankService.rerank(question, uniq, 5);
        if (reranked.isEmpty()) return "I don't have this info in your docs.";
        return generateAnswer(question, reranked);
    }
}
