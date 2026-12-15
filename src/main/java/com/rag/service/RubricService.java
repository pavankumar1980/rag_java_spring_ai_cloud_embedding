package com.rag.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.dto.RubricCriterion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * RubricService V2 - FIXES 404 on meta/llama-4-scout-17b-16e-instruct (2026-12-15).
 *
 * ROOT CAUSE:
 *   Llama 4 Scout / Maverick exist as self-hosted NIM containers, but are NOT
 *   served on the hosted cloud endpoint https://integrate.api.nvidia.com/v1
 *   (same 404 reported on NVIDIA forums for scout via integrate.api.nvidia.com).
 *   The cloud endpoint DOES serve:
 *     meta/llama-3.2-11b-vision-instruct  (best for rubric screenshots, 11B, fast)
 *     nvidia/llama-3.1-nemotron-nano-vl-8b-v1 (backup, smaller)
 *     meta/llama-3.2-90b-vision-instruct  (last resort, slower / pricier)
 *
 * FIX in V2:
 *   1) Auto-map: if configured model contains "llama-4-scout" or "llama-4-maverick"
 *      (either "meta/..." or "meta-llama/..." spelling), it is rewritten to
 *      meta/llama-3.2-11b-vision-instruct + a WARN, even if application.properties
 *      still has the old value. No properties edit required to unblock.
 *   2) Fallback chain: on 404 / 400 / empty, try the next vision model instead of
 *      returning List.of() on the first failure (old code did that - Generate died).
 *   3) Default changed back to meta/llama-3.2-11b-vision-instruct.
 *
 * Copy to: src/main/java/com/rag/service/RubricService.java (overwrite)
 * Optional in application.properties (if you want to be explicit):
 *   assignment.vision-model=meta/llama-3.2-11b-vision-instruct
 */
@Service
public class RubricService {

    private static final Logger log = LoggerFactory.getLogger(RubricService.class);

    private final RestClient restClient;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${spring.ai.openai.base-url:https://integrate.api.nvidia.com/v1}")
    private String baseUrl;

    @Value("${spring.ai.openai.api-key:}")
    private String apiKey;

    // FIXED DEFAULT: was meta/llama-4-scout-17b-16e-instruct in deployed copy -> 404
    @Value("${assignment.vision-model:meta/llama-3.2-11b-vision-instruct}")
    private String visionModel;

    // Order matters: 11B first (fast + accurate on tables), Nano VL second, 90B last.
    private static final List<String> FALLBACKS = List.of(
            "meta/llama-3.2-11b-vision-instruct",
            "nvidia/llama-3.1-nemotron-nano-vl-8b-v1",
            "meta/llama-3.2-90b-vision-instruct"
    );

    public RubricService(RestClient restClient) {
        this.restClient = restClient;
    }

    public List<RubricCriterion> parseRubricImage(MultipartFile file) {
        if (file == null || file.isEmpty()) return List.of();
        try {
            return parseRubricImage(file.getBytes(), file.getContentType());
        } catch (Exception e) {
            log.warn("[Rubric] Read upload failed: {}", e.getMessage());
            return List.of();
        }
    }

    public List<RubricCriterion> parseRubricImage(byte[] imageBytes, String contentType) {
        if (imageBytes == null || imageBytes.length == 0) return List.of();
        String mime = (contentType == null || contentType.isBlank()) ? "image/png" : contentType;
        String b64 = Base64.getEncoder().encodeToString(imageBytes);
        String prompt = "You are a rubric parser. Read this rubric screenshot and return ONLY a JSON array, no markdown, no explanation. "
                + "Each element must be: {\"criterion_name\": string, \"max_points\": number, "
                + "\"exceeds_criteria\": string, \"meets_criteria\": string, \"below_criteria\": string}. "
                + "If a column is missing, use empty string. If max_points is missing, use 0. "
                + "Preserve the exact criterion names and criteria text from the image.";

        // Build candidate list: configured (normalized) first, then fallbacks, deduped.
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        candidates.add(normalizeModel(visionModel));
        candidates.addAll(FALLBACKS);

        for (String model : candidates) {
            try {
                String text = callVision(model, b64, mime, prompt);
                List<RubricCriterion> parsed = parseRubricJson(text);
                if (!parsed.isEmpty()) {
                    if (!model.equals(normalizeModel(visionModel))) {
                        log.info("[Rubric] Vision succeeded with fallback model: {}", model);
                    }
                    return parsed;
                }
                log.warn("[Rubric] Vision returned empty for {}, trying next model", model);
            } catch (Exception e) {
                // 404 = model not served on this endpoint, 400 = payload rejected, etc.
                // Do NOT give up - try next model. Old code returned empty here.
                log.warn("[Rubric] Vision call failed ({}): {} - trying next fallback", model, oneLine(e.getMessage()));
            }
        }
        log.warn("[Rubric] All vision models failed, UI should fall back to manual JSON paste");
        return List.of();
    }

    /**
     * Single vision call for one model. Throws on HTTP error so caller can fall back.
     * Kept separate so the fallback loop stays readable.
     */
    private String callVision(String model, String b64, String mime, String prompt) throws Exception {
        Map<String, Object> imagePart = Map.of(
                "type", "image_url",
                "image_url", Map.of("url", "data:" + mime + ";base64," + b64));
        Map<String, Object> textPart = Map.of("type", "text", "text", prompt);
        Map<String, Object> body = Map.of(
                "model", model,
                "messages", List.of(Map.of("role", "user", "content", List.of(textPart, imagePart))),
                "temperature", 0,
                "max_tokens", 4000);
        String json = restClient.post()
                .uri(baseUrl + "/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .body(String.class);
        JsonNode root = mapper.readTree(json);
        String text = root.path("choices").path(0).path("message").path("content").asText("");
        if (text == null || text.isBlank()) {
            text = root.path("choices").path(0).path("message").path("reasoning_content").asText("");
        }
        return text == null ? "" : text;
    }

    /**
     * Maps models that are NOT served on integrate.api.nvidia.com to the working one.
     * Handles both spellings: "meta/llama-4-scout..." and "meta-llama/llama-4-scout...".
     */
    private String normalizeModel(String m) {
        if (m == null || m.isBlank()) return FALLBACKS.get(0);
        String s = m.strip();
        String lower = s.toLowerCase();
        if (lower.contains("llama-4-scout") || lower.contains("llama-4-maverick") || lower.contains("llama_4")) {
            log.warn("[Rubric] Configured vision model '{}' is NOT served on integrate.api.nvidia.com (404) - auto-mapping to {}",
                    s, FALLBACKS.get(0));
            return FALLBACKS.get(0);
        }
        return s;
    }

    private String oneLine(String s) {
        if (s == null) return "";
        return s.replaceAll("\\s+", " ").strip();
    }

    /** Manual fallback: user pastes rubric JSON directly. Accepts array or {"criteria": [...]}. */
    public List<RubricCriterion> parseRubricJson(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            String json = raw.strip();
            if (json.startsWith("```")) {
                json = json.replaceFirst("(?s)^```(?:json)?\\s*", "").replaceFirst("(?s)```\\s*$", "").strip();
            }
            int start = json.indexOf('[');
            int end = json.lastIndexOf(']');
            if (start >= 0 && end > start) json = json.substring(start, end + 1);
            JsonNode arr = mapper.readTree(json);
            if (arr.isObject() && arr.has("criteria")) arr = arr.get("criteria");
            if (!arr.isArray()) return List.of();
            List<RubricCriterion> out = new ArrayList<>();
            for (JsonNode n : arr) {
                String name = text(n, "criterion_name", "criterionName", "criterion", "name");
                double max = n.has("max_points") ? n.get("max_points").asDouble(0)
                        : n.has("maxPoints") ? n.get("maxPoints").asDouble(0) : 0;
                String exceeds = text(n, "exceeds_criteria", "exceedsCriteria", "exceeds", "exceeds_expectation");
                String meets = text(n, "meets_criteria", "meetsCriteria", "meets", "meets_expectation");
                String below = text(n, "below_criteria", "belowCriteria", "below", "below_expectation");
                if (!name.isBlank()) out.add(new RubricCriterion(name.strip(), max, exceeds, meets, below));
            }
            return out;
        } catch (Exception e) {
            log.warn("[Rubric] JSON parse failed: {}", e.getMessage());
            return List.of();
        }
    }

    private String text(JsonNode n, String... keys) {
        for (String k : keys) {
            if (n.has(k) && !n.get(k).isNull()) return n.get(k).asText("");
        }
        return "";
    }
}
