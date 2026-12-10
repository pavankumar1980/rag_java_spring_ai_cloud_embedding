package com.rag.service;

import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * DAY 1 SHARED: BM25Okapi in Python.
 * No built-in in Spring AI, so we implement same BM25: k1=1.5, b=0.75.
 */
@Service
public class Bm25Service {

    private List<Document> docs = new ArrayList<>();
    private List<List<String>> tokenized = new ArrayList<>();
    private Map<String, Double> idf = new HashMap<>();
    private double avgLen = 0;

    public void buildIndex(List<Document> documents) {
        this.docs = new ArrayList<>(documents);
        this.tokenized = new ArrayList<>();
        Map<String, Integer> docFreq = new HashMap<>();
        int totalLen = 0;
        for (Document d : docs) {
            List<String> tokens = tokenize(d.getText());
            tokenized.add(tokens);
            totalLen += tokens.size();
            for (String t : new HashSet<>(tokens)) {
                docFreq.put(t, docFreq.getOrDefault(t, 0) + 1);
            }
        }
        avgLen = docs.isEmpty() ? 0 : (double) totalLen / docs.size();
        int n = docs.size();
        idf.clear();
        for (Map.Entry<String, Integer> e : docFreq.entrySet()) {
            double idfVal = Math.log(1 + (n - e.getValue() + 0.5) / (e.getValue() + 0.5));
            idf.put(e.getKey(), idfVal);
        }
    }

    public List<Document> search(String query, int topK) {
        if (docs.isEmpty()) return List.of();
        List<String> qTokens = tokenize(query);
        double k1 = 1.5, b = 0.75;
        List<Scored> scored = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) {
            List<String> docTokens = tokenized.get(i);
            Map<String, Integer> freq = new HashMap<>();
            for (String t : docTokens) freq.put(t, freq.getOrDefault(t, 0) + 1);
            double score = 0;
            for (String q : qTokens) {
                int f = freq.getOrDefault(q, 0);
                if (f == 0) continue;
                double idfVal = idf.getOrDefault(q, 0.0);
                double denom = f + k1 * (1 - b + b * docTokens.size() / Math.max(1, avgLen));
                score += idfVal * (f * (k1 + 1) / denom);
            }
            if (score > 0) scored.add(new Scored(docs.get(i), score));
        }
        scored.sort((a, b2) -> Double.compare(b2.score, a.score));
        List<Document> out = new ArrayList<>();
        for (int i = 0; i < Math.min(topK, scored.size()); i++) out.add(scored.get(i).doc);
        return out;
    }

    private List<String> tokenize(String text) {
        if (text == null) return List.of();
        return Arrays.asList(text.toLowerCase().split("\\W+"));
    }

    private record Scored(Document doc, double score) {}
}
