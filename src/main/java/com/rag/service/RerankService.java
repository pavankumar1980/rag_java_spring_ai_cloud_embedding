package com.rag.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.*;

/**
 * DAY 1-4 SHARED: rerank_docs in Python.
 * Minimal payload only: model + query.text + passages.text. No truncate, no top_n.
 * Batch -> 422 single-by-single -> local BGE fallback.
 */
@Service
public class RerankService {

    private static final Logger log = LoggerFactory.getLogger(RerankService.class);

    private final RestClient restClient;
    private final EmbeddingModel embeddingModel;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${rag.rerank-model:nvidia/nemotron-3.5-rerank-8b}")
    private String rerankModel;

    @Value("${rag.rerank-url:https://ai.api.nvidia.com/v1/retrieval/nvidia/nemotron-3.5-rerank-8b/reranking}")
    private String rerankUrl;

    @Value("${spring.ai.openai.api-key:}")
    private String apiKey;

    public RerankService(RestClient restClient, EmbeddingModel embeddingModel) {
        this.restClient = restClient;
        this.embeddingModel = embeddingModel;
    }

    public List<Document> rerank(String query, List<Document> docs, int topN) {
        if (docs == null || docs.isEmpty()) return List.of();
        List<Document> clean = new ArrayList<>();
        for (Document d : docs) {
            String t = d.getText() == null ? "" : d.getText().trim();
            if (t.length() >= 20) clean.add(d);
            if (clean.size() >= 20) break;
        }
        if (clean.isEmpty()) return docs.subList(0, Math.min(topN, docs.size()));

        try {
            List<Map<String, Object>> rankings = callRerankApi(query, clean);
            rankings.sort((a, b) -> Double.compare(
                    ((Number) b.getOrDefault("logit", 0)).doubleValue(),
                    ((Number) a.getOrDefault("logit", 0)).doubleValue()));
            List<Document> out = new ArrayList<>();
            for (int i = 0; i < Math.min(topN, rankings.size()); i++) {
                int idx = ((Number) rankings.get(i).get("index")).intValue();
                if (idx >= 0 && idx < clean.size()) {
                    Document orig = clean.get(idx);
                    Map<String, Object> meta = new HashMap<>(orig.getMetadata());
                    meta.put("rerank_score", rankings.get(i).get("logit"));
                    out.add(new Document(orig.getText(), meta));
                }
            }
            if (!out.isEmpty()) {
                System.out.println("[Rerank] OK");
                return out;
            }
            return clean.subList(0, Math.min(topN, clean.size()));
        } catch (Exception e) {
            log.warn("[Rerank] Batch failed: {}", e.getMessage());
            if (e.getMessage() != null && e.getMessage().contains("422")) {
                List<Document> scored = new ArrayList<>();
                for (Document d : clean) {
                    try {
                        List<Map<String, Object>> r = callRerankApi(query, List.of(d));
                        if (!r.isEmpty()) {
                            Map<String, Object> meta = new HashMap<>(d.getMetadata());
                            meta.put("rerank_score", r.get(0).get("logit"));
                            scored.add(new Document(d.getText(), meta));
                        }
                    } catch (Exception ignored) {}
                }
                if (!scored.isEmpty()) {
                    scored.sort((a, b) -> Double.compare(
                            ((Number) b.getMetadata().getOrDefault("rerank_score", 0)).doubleValue(),
                            ((Number) a.getMetadata().getOrDefault("rerank_score", 0)).doubleValue()));
                    return scored.subList(0, Math.min(topN, scored.size()));
                }
            }
            System.out.println("[Rerank] Using LOCAL BGE rerank");
            return localRerank(query, clean, topN);
        }
    }

    private List<Map<String, Object>> callRerankApi(String query, List<Document> passageDocs) throws Exception {
        List<Map<String, Object>> passages = new ArrayList<>();
        for (Document d : passageDocs) {
            String t = d.getText();
            passages.add(Map.of("text", t.substring(0, Math.min(800, t.length()))));
        }
        Map<String, Object> payload = Map.of(
                "model", rerankModel.strip(),
                "query", Map.of("text", query.substring(0, Math.min(1000, query.length()))),
                "passages", passages
        );
        String json = restClient.post()
                .uri(rerankUrl)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .body(payload)
                .retrieve()
                .body(String.class);
        JsonNode root = mapper.readTree(json);
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode n : root.path("rankings")) {
            Map<String, Object> m = new HashMap<>();
            m.put("index", n.path("index").asInt());
            m.put("logit", n.path("logit").asDouble(0));
            out.add(m);
        }
        return out;
    }

    public List<Document> localRerank(String query, List<Document> docs, int topN) {
        try {
            float[] qEmb = embeddingModel.embed(query);
            Set<String> qWords = new HashSet<>();
            for (String w : query.toLowerCase().split("\\W+")) if (w.length() > 3) qWords.add(w);
            List<Scored> scored = new ArrayList<>();
            for (Document d : docs.subList(0, Math.min(20, docs.size()))) {
                float[] dEmb = embeddingModel.embed(d.getText().substring(0, Math.min(1000, d.getText().length())));
                double cos = cosine(qEmb, dEmb);
                long hits = qWords.stream().filter(w -> d.getText().toLowerCase().contains(w)).count();
                double kw = qWords.isEmpty() ? 0 : (double) hits / qWords.size();
                Map<String, Object> meta = new HashMap<>(d.getMetadata());
                meta.put("rerank_score", 0.7 * cos + 0.3 * kw);
                scored.add(new Scored(new Document(d.getText(), meta), 0.7 * cos + 0.3 * kw));
            }
            scored.sort((a, b) -> Double.compare(b.score, a.score));
            List<Document> out = new ArrayList<>();
            for (int i = 0; i < Math.min(topN, scored.size()); i++) out.add(scored.get(i).doc);
            return out;
        } catch (Exception e) {
            log.error("[Local Rerank] {}", e.getMessage());
            return docs.subList(0, Math.min(topN, docs.size()));
        }
    }

    private double cosine(float[] a, float[] b) {
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i];
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb) + 1e-9);
    }

    private record Scored(Document doc, double score) {}
}
