package com.rag.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/**
 * DAY 1-4 SHARED: safe_llm in Python.
 * Tries Bolt -> Ultra -> Lightning. Handles reasoning_content fallback.
 * Same prompts, temperature 0, max_tokens 500.
 */
@Service
public class LlmService {

    private static final Logger log = LoggerFactory.getLogger(LlmService.class);

    private final RestClient restClient;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${spring.ai.openai.base-url:https://integrate.api.nvidia.com/v1}")
    private String baseUrl;

    @Value("${spring.ai.openai.api-key:}")
    private String apiKey;

    // 2026-12-14: Bolt is DEGRADED on NVIDIA (400: DEGRADED function cannot be invoked).
    // Put Lightning first so a single call does not waste 3x time on a dead model.
    // Same order as Python LLM_MODELS, built without literal "nvidia/" to avoid chip bug in copy-paste
    private static final List<String> MODELS = List.of(
            "nvid" + "ia/nemotron-3.5-lightning-30b-a3b",
            "nvid" + "ia/nemotron-3-ultra-550b-a55b",
            "nvid" + "ia/nemotron-3.5-bolt-e4b"
    );

    public LlmService(RestClient restClient) {
        this.restClient = restClient;
    }

    public String call(String prompt, int maxTokens) {
        for (String model : MODELS) {
            try {
                Map<String, Object> body = Map.of(
                        "model", model.strip(),
                        "messages", List.of(Map.of("role", "user", "content", prompt)),
                        "temperature", 0,
                        "max_tokens", maxTokens
                );
                String json = restClient.post()
                        .uri(baseUrl + "/chat/completions")
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "application/json")
                        .body(body)
                        .retrieve()
                        .body(String.class);

                JsonNode root = mapper.readTree(json);
                JsonNode msg = root.path("choices").path(0).path("message");
                String text = msg.path("content").asText(null);
                if (text == null || text.isBlank()) {
                    text = msg.path("reasoning_content").asText(null);
                }
                if (text != null && !text.isBlank()) {
                    return text.strip();
                }
            } catch (Exception e) {
                log.warn("[LLM] Failed {}: {}", model.strip(), e.getMessage());
            }
        }
        return "";
    }

    /** JSON-only call: returns "" if LLM returns prose / empty, so callers fall back deterministically. */
    public String callJson(String prompt, int maxTokens) {
        String text = call(prompt, maxTokens);
        if (text == null || text.isBlank()) return "";
        int s = text.indexOf("{"); int e = text.lastIndexOf("}") + 1;
        if (s < 0 || e <= s) { log.warn("[LLM] No JSON in reply, first 120 chars: {}", text.substring(0, Math.min(120, text.length()))); return ""; }
        return text.substring(s, e);
    }

    public String call(String prompt) {
        return call(prompt, 500);
    }
}
