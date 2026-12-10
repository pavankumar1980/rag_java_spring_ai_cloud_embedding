package com.rag.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * DAY 1 - Hybrid + Rerank + Cite
 * Python app.py equivalent. Collection day-1, chunk 600/100, hybrid Chroma n=15 + BM25 n=15, rerank top 5, cite [Source 1]
 */
@Service
public class Day1Service {

    private static final Logger log = LoggerFactory.getLogger(Day1Service.class);

    protected final LlmService llmService;
    protected final IngestService ingestService;
    protected final Bm25Service bm25Service;
    protected final RerankService rerankService;

    protected final Map<String, List<Document>> docsCache = new HashMap<>();
    protected final Map<String, VectorStore> storeCache = new HashMap<>();

    public Day1Service(LlmService llmService, IngestService ingestService, Bm25Service bm25Service, RerankService rerankService) {
        this.llmService = llmService;
        this.ingestService = ingestService;
        this.bm25Service = bm25Service;
        this.rerankService = rerankService;
    }

    protected VectorStore getStore(String collection) {
        if (storeCache.containsKey(collection)) return storeCache.get(collection);
        VectorStore store = ingestService.getOrCreateStore(collection);
        storeCache.put(collection, store);
        return store;
    }

    protected List<Document> retrieveForQuery(String collection, String queryText, int n) {
        VectorStore store = getStore(collection);
        List<Document> results = new ArrayList<>();
        try {
            List<Document> vec = store.similaritySearch(SearchRequest.builder().query(queryText).topK(n).build());
            results.addAll(vec);
        } catch (Exception e) {
            log.error("[Vector] {}", e.getMessage());
        }
        try {
            List<Document> bm25Docs = bm25Service.search(queryText, n);
            results.addAll(bm25Docs);
        } catch (Exception e) {
            log.error("[BM25] {}", e.getMessage());
        }
        Set<String> seen = new HashSet<>();
        List<Document> deduped = new ArrayList<>();
        for (Document d : results) {
            String k = d.getText().substring(0, Math.min(200, d.getText().length()));
            if (!seen.contains(k)) {
                seen.add(k);
                deduped.add(d);
            }
        }
        return deduped;
    }

    protected String buildContext(List<Document> docs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < docs.size(); i++) {
            sb.append("\n[Source ").append(i + 1).append("] ").append(docs.get(i).getText()).append("\n");
        }
        return sb.toString();
    }

    protected String generateAnswer(String question, List<Document> docs) {
        String context = buildContext(docs);
        String prompt = "Answer ONLY using sources. If not in sources, say 'I don't have this info in your docs.' Cite like [Source 1].\n"
                + "Question: " + question + "\nSources:" + context + "\nAnswer:";
        String text = llmService.call(prompt, 500);
        return (text == null || text.isBlank()) ? "I don't have this info in your docs." : text;
    }

    public List<String> getSources(List<Document> docs) {
        List<String> out = new ArrayList<>();
        for (Document d : docs) out.add(String.valueOf(d.getMetadata().getOrDefault("source", "unknown")));
        return out;
    }

    public String askDay1(String question) {
        String collection = "day-1";
        getStore(collection);
        List<Document> candidates = retrieveForQuery(collection, question, 15);
        List<Document> reranked = rerankService.rerank(question, candidates, 5);
        if (reranked.isEmpty()) return "I don't have this info in your docs.";
        return generateAnswer(question, reranked);
    }
}
