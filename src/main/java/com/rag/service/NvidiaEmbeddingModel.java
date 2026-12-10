package com.rag.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.AbstractEmbeddingModel;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingOptionsBuilder;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.web.client.RestClient;

import java.util.*;

/**
 * NVIDIA Nemotron 3.5 Embed 8B via https://integrate.api.nvidia.com/v1/embeddings
 * Native 4096-dim, truncated here to rag.embedding-dimensions (1024) for Chroma speed/storage.
 * input_type heuristic: batch (>1) = passage (ingest), single = query (search).
 *
 * FIX for 422 "input rejected by content safety screening":
 * - 422 is NOT transient. Retrying the same batch 3x always fails and kills the whole ingest.
 * - On 422, split the batch of 10 into singles, embed each one.
 * - The 1 bad chunk gets a zero vector (same index, same count) so Chroma stays aligned.
 *   That chunk will just never match well in search. All other 9 chunks in the batch are saved.
 * - Non-422 errors (429/500) still retry 3x with backoff as before.
 */
public class NvidiaEmbeddingModel extends AbstractEmbeddingModel {

    private static final Logger log = LoggerFactory.getLogger(NvidiaEmbeddingModel.class);

    private final RestClient restClient;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String apiKey;
    private final String model;
    private final int dimensions;
    private final String embedUrl;

    public NvidiaEmbeddingModel(RestClient restClient, String apiKey, String model, int dimensions, String embedUrl) {
        this.restClient = restClient;
        this.apiKey = apiKey;
        this.model = model;
        this.dimensions = dimensions;
        this.embedUrl = embedUrl;
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<String> inputs = request.getInstructions();
        if (inputs == null || inputs.isEmpty()) return new EmbeddingResponse(List.of());
        List<Embedding> all = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i += 10) {
            List<String> batch = inputs.subList(i, Math.min(i + 10, inputs.size()));
            all.addAll(embedBatch(batch));
        }
        return new EmbeddingResponse(all);
    }

    @Override
    public float[] embed(Document document) {
        EmbeddingResponse resp = call(new EmbeddingRequest(
                List.of(document.getText()),
                EmbeddingOptionsBuilder.builder().withModel(model).build()));
        if (resp.getResults() == null || resp.getResults().isEmpty()) return new float[dimensions];
        return resp.getResults().get(0).getOutput();
    }

    private boolean is422(Exception e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        return m.contains("422") || m.contains("content safety") || m.contains("Unprocessable");
    }

    private List<Embedding> embedBatch(List<String> batch) {
        String inputType = batch.size() > 1 ? "passage" : "query";
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return callNvidia(batch, inputType);
            } catch (Exception e) {
                // 422: do NOT retry same batch, split to singles immediately
                if (is422(e)) {
                    log.warn("[Embed] 422 safety in batch of {}, splitting to singles to isolate bad chunk", batch.size());
                    return embedSplitToSingles(batch, inputType);
                }
                log.warn("[Embed] Attempt {}/3 failed: {}", attempt, e.getMessage());
                if (attempt == 3) throw new RuntimeException("NVIDIA embed failed: " + e.getMessage(), e);
                try { Thread.sleep(1000L * attempt); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
        }
        return List.of();
    }

    private List<Embedding> embedSplitToSingles(List<String> batch, String inputType) {
        List<Embedding> out = new ArrayList<>();
        for (int i = 0; i < batch.size(); i++) {
            String text = batch.get(i);
            try {
                List<Embedding> one = callNvidia(List.of(text), inputType);
                // callNvidia returns index 0 for a single, remap to batch index i
                float[] vec = one.get(0).getOutput();
                out.add(new Embedding(vec, i));
            } catch (Exception e) {
                if (is422(e)) {
                    String preview = text.length() > 120 ? text.substring(0, 120).replaceAll("\\s+", " ") + "..." : text.replaceAll("\\s+", " ");
                    log.warn("[Embed] Skipping 422 chunk in batch, index {} -> zero vector. Preview: {}", i, preview);
                    out.add(new Embedding(new float[dimensions], i));
                } else {
                    // Real API error on single, retry twice then fail - do not hide outage
                    throw new RuntimeException("NVIDIA embed failed on single: " + e.getMessage(), e);
                }
            }
        }
        out.sort(Comparator.comparingInt(Embedding::getIndex));
        return out;
    }

    private List<Embedding> callNvidia(List<String> batch, String inputType) throws Exception {
        Map<String, Object> body = Map.of(
                "model", model.strip(),
                "input", batch,
                "input_type", inputType,
                "dimensions", dimensions
        );
        String json = restClient.post()
                .uri(embedUrl)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(String.class);
        JsonNode data = mapper.readTree(json).path("data");
        List<Embedding> out = new ArrayList<>();
        for (JsonNode n : data) {
            JsonNode arr = n.path("embedding");
            float[] vec = new float[arr.size()];
            for (int j = 0; j < arr.size(); j++) vec[j] = (float) arr.get(j).asDouble();
            out.add(new Embedding(vec, n.path("index").asInt(0)));
        }
        out.sort(Comparator.comparingInt(Embedding::getIndex));
        return out;
    }

    @Override
    public int dimensions() {
        return dimensions;
    }
}
