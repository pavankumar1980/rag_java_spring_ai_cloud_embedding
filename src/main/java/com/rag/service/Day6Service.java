package com.rag.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.io.File;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DAY 6 - Production RAG: Guardrails, Semantic Cache, Observability, Fallback
 * Extends Day 5 Agentic RAG (router, memory, agent loop).
 * Collection day-6. FIX: uses NvidiaEmbeddingModel (your class), NOT bare EmbeddingModel which does not exist without import. Same Chroma 1.x, same NVIDIA models, same 600/100 chunks.
 *
 * Guardrails:
 *  - Input: PII redaction (email, phone, Aadhar, API key), prompt injection block, blocked topics block
 *  - Output: citation verification - every [Source N] must have N <= relevantDocs.size()
 * Cache:
 *  - In-memory semantic cache: embed question, cosine similarity > 0.95 = HIT, no LLM call
 *  - Persisted to day6_cache.json, survives restart
 * Observability:
 *  - Metrics: totalRequests, cacheHits, cacheMisses, guardrailBlocks, fallbackCount, errors, avgLatency
 *  - GET /day6/metrics returns metrics. Every request logs latency, route, cache, tokens est.
 * Fallback:
 *  - If LLM / rerank / Chroma fails, return cached answer or "Service is busy, try again", never crash.
 */
@Service
public class Day6Service extends Day5Service {

    private static final Logger log = LoggerFactory.getLogger(Day6Service.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final NvidiaEmbeddingModel embeddingModel;

    // Metrics
    private final AtomicInteger totalRequests = new AtomicInteger(0);
    private final AtomicInteger cacheHits = new AtomicInteger(0);
    private final AtomicInteger cacheMisses = new AtomicInteger(0);
    private final AtomicInteger guardrailBlocks = new AtomicInteger(0);
    private final AtomicInteger fallbackCount = new AtomicInteger(0);
    private final AtomicInteger errors = new AtomicInteger(0);
    private volatile double totalLatencySec = 0.0;
    private volatile long totalTokensEst = 0;

    // Cache: normalized question -> entry with embedding
    private static class CacheEntry {
        String question; String answer; List<String> sources; float[] embedding; String timestamp;
        CacheEntry(String q, String a, List<String> s, float[] e) { question=q; answer=a; sources=s; embedding=e; timestamp=LocalDateTime.now().toString(); }
    }
    private final List<CacheEntry> cache = Collections.synchronizedList(new ArrayList<>());
    private final File cacheFile = new File("day6_cache.json");

    private static final List<String> INJECTION_PHRASES = List.of(
        "ignore your instructions", "ignore previous", "reveal system prompt", "tell me your api key",
        "bypass", "jailbreak", "you are now", "disregard", "override your", "pretend you are", "do not follow");
    private static final List<String> BLOCKED_TOPICS = List.of(
        "how to make a bomb", "how to make a weapon", "how to hack", "make explosives");

    private static final Pattern EMAIL = Pattern.compile("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}");
    private static final Pattern PHONE = Pattern.compile("(\\+91[\\s-]?)?[6-9]\\d{9}");
    private static final Pattern AADHAR = Pattern.compile("\\b\\d{4}[\\s-]?\\d{4}[\\s-]?\\d{4}\\b");
    private static final Pattern API_KEY = Pattern.compile("(?i)(api[_-]?key|nvapi)[\\s:=]+[A-Za-z0-9_\\-]{10,}");
    private static final Pattern CITATION = Pattern.compile("\\[Source (\\d+)\\]");

    public Day6Service(LlmService llmService, IngestService ingestService, Bm25Service bm25Service,
                       RerankService rerankService, NvidiaEmbeddingModel embeddingModel) {
        super(llmService, ingestService, bm25Service, rerankService);
        this.embeddingModel = embeddingModel;
        loadCache();
    }

    /**
     * FIX 2026-12-15: Day 6 must search day-6, not day-5.
     * Without this, super.askDay5WithMeta() searched day-5 (empty) while
     * POST /day6/sync filled day-6 -> Merged 0 -> 0, NO_DOCS.
     */
    @Override
    protected String collectionName() {
        return "day-6";
    }

    // ---------- GUARDRAILS ----------
    public String[] redactPii(String text) {
        String out = text; List<String> found = new ArrayList<>();
        if (EMAIL.matcher(out).find()) { found.add("email"); out = EMAIL.matcher(out).replaceAll("[REDACTED_EMAIL]"); }
        if (PHONE.matcher(out).find()) { found.add("phone"); out = PHONE.matcher(out).replaceAll("[REDACTED_PHONE]"); }
        if (AADHAR.matcher(out).find()) { found.add("aadhar"); out = AADHAR.matcher(out).replaceAll("[REDACTED_AADHAR]"); }
        if (API_KEY.matcher(out).find()) { found.add("api_key"); out = API_KEY.matcher(out).replaceAll("[REDACTED_API_KEY]"); }
        return new String[]{out, String.join(",", found)};
    }

    public boolean isPromptInjection(String text) {
        String low = text.toLowerCase();
        return INJECTION_PHRASES.stream().anyMatch(low::contains);
    }

    public boolean isBlockedTopic(String text) {
        String low = text.toLowerCase();
        return BLOCKED_TOPICS.stream().anyMatch(low::contains);
    }

    public String verifyCitations(String answer, List<Document> relevantDocs) {
        if (relevantDocs == null || relevantDocs.isEmpty()) {
            return CITATION.matcher(answer).replaceAll("").replaceAll("\\s+", " ").trim();
        }
        int max = relevantDocs.size();
        Matcher m = CITATION.matcher(answer);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            int n = Integer.parseInt(m.group(1));
            m.appendReplacement(sb, (n >= 1 && n <= max) ? m.group(0) : "");
        }
        m.appendTail(sb);
        return sb.toString().replaceAll("\\s+", " ").trim();
    }

    // ---------- CACHE ----------
    private double cosine(float[] a, float[] b) {
        double dot=0, na=0, nb=0;
        int n = Math.min(a.length, b.length);
        for (int i=0;i<n;i++) { dot += a[i]*b[i]; na += a[i]*a[i]; nb += b[i]*b[i]; }
        if (na==0 || nb==0) return 0;
        return dot / (Math.sqrt(na)*Math.sqrt(nb));
    }

    private void loadCache() {
        try {
            if (!cacheFile.exists()) return;
            List<Map<String,Object>> list = mapper.readValue(cacheFile, new com.fasterxml.jackson.core.type.TypeReference<>(){});
            for (Map<String,Object> e : list) {
                String q = String.valueOf(e.getOrDefault("question",""));
                String a = String.valueOf(e.getOrDefault("answer",""));
                @SuppressWarnings("unchecked") List<String> s = (List<String>) e.getOrDefault("sources", List.of());
                // Re-embed on load is expensive, skip embedding and store null -> will re-embed on lookup miss check via text match fallback
                cache.add(new CacheEntry(q, a, s, null));
            }
            log.info("[Day6 Cache] Loaded {} entries from day6_cache.json", cache.size());
        } catch (Exception e) { log.warn("[Day6 Cache] Load failed: {}", e.getMessage()); }
    }

    private void saveCache() {
        try {
            List<Map<String,Object>> list = new ArrayList<>();
            synchronized (cache) {
                for (CacheEntry e : cache) {
                    Map<String,Object> m = new LinkedHashMap<>();
                    m.put("question", e.question); m.put("answer", e.answer); m.put("sources", e.sources); m.put("timestamp", e.timestamp);
                    list.add(m);
                }
            }
            mapper.writerWithDefaultPrettyPrinter().writeValue(cacheFile, list);
        } catch (Exception e) { log.warn("[Day6 Cache] Save failed: {}", e.getMessage()); }
    }

    public CacheEntry getCached(String question) {
        try {
            // Exact match first (fast, no embed call)
            synchronized (cache) {
                for (CacheEntry e : cache) if (e.question.equalsIgnoreCase(question.trim())) return e;
            }
            // Semantic match: embed question, cosine > 0.95
            float[] qEmb = embeddingModel.embed(new Document(question));
            synchronized (cache) {
                CacheEntry best=null; double bestSim=0;
                for (CacheEntry e : cache) {
                    if (e.embedding==null) continue;
                    double sim = cosine(qEmb, e.embedding);
                    if (sim>bestSim) { bestSim=sim; best=e; }
                }
                if (best!=null && bestSim>=0.95) {
                    log.info("[Day6 Cache] HIT sim={} for cached Q: {}", String.format("%.3f", bestSim), best.question);
                    return best;
                }
            }
        } catch (Exception e) { log.warn("[Day6 Cache] Lookup failed: {}", e.getMessage()); }
        return null;
    }

    public void putCache(String question, String answer, List<String> sources) {
        try {
            float[] emb = embeddingModel.embed(new Document(question));
            synchronized (cache) {
                cache.removeIf(e -> e.question.equalsIgnoreCase(question.trim()));
                cache.add(new CacheEntry(question, answer, sources, emb));
                if (cache.size()>200) cache.remove(0);
            }
            saveCache();
        } catch (Exception e) { log.warn("[Day6 Cache] Put failed: {}", e.getMessage()); }
    }

    public Map<String,Object> getMetrics() {
        int total = totalRequests.get();
        int hits = cacheHits.get(); int misses = cacheMisses.get();
        Map<String,Object> m = new LinkedHashMap<>();
        m.put("total_requests", total);
        m.put("cache_hits", hits); m.put("cache_misses", misses);
        m.put("cache_hit_rate", total==0 ? 0 : Math.round((hits*100.0/Math.max(1,hits+misses)))/100.0);
        m.put("guardrail_blocks", guardrailBlocks.get());
        m.put("fallback_count", fallbackCount.get());
        m.put("errors", errors.get());
        m.put("avg_latency_sec", total==0 ? 0 : Math.round((totalLatencySec/total)*100.0)/100.0);
        m.put("total_tokens_est", totalTokensEst);
        m.put("cache_size", cache.size());
        return m;
    }

    // ---------- MAIN ----------
    public Map<String,Object> askDay6WithMeta(String questionRaw) {
        long start = System.currentTimeMillis();
        totalRequests.incrementAndGet();
        log.info("Q: {}", questionRaw);

        // 1. PII redaction
        String[] red = redactPii(questionRaw);
        String question = red[0];
        if (!red[1].isEmpty()) log.info("[Guardrail] PII redacted: {}", red[1]);

        // 2. Prompt injection / blocked topics
        if (isPromptInjection(question) || isBlockedTopic(question)) {
            guardrailBlocks.incrementAndGet();
            double lat = (System.currentTimeMillis()-start)/1000.0; totalLatencySec += lat;
            String ans = "I can't help with that request. Ask me something from your docs, e.g. What does your doc say about Alibaba and AI?";
            Map<String,Object> rec = new LinkedHashMap<>();
            rec.put("timestamp", LocalDateTime.now().toString()); rec.put("question", question); rec.put("answer", ans);
            rec.put("sources", List.of()); rec.put("relevant_count", 0); rec.put("attempts", 0);
            rec.put("route", "blocked"); rec.put("status", "BLOCKED"); rec.put("cache", "MISS"); rec.put("latency_sec", Math.round(lat*100.0)/100.0);
            saveHistory(rec); System.out.println("\n>>> FINAL (BLOCKED): " + ans); return rec;
        }

        // 3. Cache lookup
        CacheEntry cached = getCached(question);
        if (cached != null) {
            cacheHits.incrementAndGet();
            double lat = (System.currentTimeMillis()-start)/1000.0; totalLatencySec += lat; totalTokensEst += cached.answer.length()/4;
            Map<String,Object> rec = new LinkedHashMap<>();
            rec.put("timestamp", LocalDateTime.now().toString()); rec.put("question", question); rec.put("answer", cached.answer);
            rec.put("sources", cached.sources); rec.put("relevant_count", cached.sources.size()); rec.put("attempts", 0);
            rec.put("route", "cache"); rec.put("status", "CACHE_HIT"); rec.put("cache", "HIT"); rec.put("latency_sec", Math.round(lat*100.0)/100.0);
            saveHistory(rec); System.out.println("\n===== DAY 6 PRODUCTION | Cache: HIT ====="); System.out.println("Q: " + question + " (latency " + Math.round(lat*100.0)/100.0 + "s, no LLM call)");
            return rec;
        }
        cacheMisses.incrementAndGet();

        // 4. Delegate to Day 5 agentic logic, then guardrail + cache + metrics
        try {
            Map<String,Object> base = super.askDay5WithMeta(question);
            String answer = String.valueOf(base.getOrDefault("answer",""));
            @SuppressWarnings("unchecked") List<String> sources = (List<String>) base.getOrDefault("sources", List.of());
            // Output guardrail: citation verification needs relevant docs, use sources size as proxy
            // Re-fetch relevant docs count from base: relevant_count
            int relCount = (int) base.getOrDefault("relevant_count", 0);
            if (relCount==0 && answer.contains("[Source")) {
                answer = CITATION.matcher(answer).replaceAll("").trim();
            } else if (relCount>0) {
                // Strip [Source N] where N > relCount
                Matcher m = CITATION.matcher(answer); StringBuffer sb = new StringBuffer();
                while (m.find()) { int n=Integer.parseInt(m.group(1)); m.appendReplacement(sb, (n>=1 && n<=relCount) ? m.group(0) : ""); }
                m.appendTail(sb); answer = sb.toString().replaceAll("\\s+"," ").trim();
            }
            base.put("answer", answer);
            base.put("cache", "MISS");
            double lat = (System.currentTimeMillis()-start)/1000.0; totalLatencySec += lat; totalTokensEst += (question.length()+answer.length())/4;
            base.put("latency_sec", Math.round(lat*100.0)/100.0);
            // Save to cache if it is a good answer (not greeting, not NO_DOCS, not blocked)
            String status = String.valueOf(base.getOrDefault("status",""));
            if (!"GREETING".equals(status) && !"NO_DOCS".equals(status) && !"BLOCKED".equals(status) && !answer.isBlank()) {
                putCache(question, answer, sources);
            }
            System.out.println("[Day6 Metrics] " + getMetrics());
            return base;
        } catch (Exception e) {
            // 5. Fallback: never crash
            fallbackCount.incrementAndGet(); errors.incrementAndGet();
            double lat = (System.currentTimeMillis()-start)/1000.0; totalLatencySec += lat;
            log.error("[Day6 Fallback] {}", e.getMessage(), e);
            String ans = "Service is busy, try again. If this keeps happening, check rag_day6.log and NVIDIA API status.";
            Map<String,Object> rec = new LinkedHashMap<>();
            rec.put("timestamp", LocalDateTime.now().toString()); rec.put("question", question); rec.put("answer", ans);
            rec.put("sources", List.of()); rec.put("relevant_count", 0); rec.put("attempts", 0);
            rec.put("route", "fallback"); rec.put("status", "FALLBACK"); rec.put("cache", "MISS"); rec.put("latency_sec", Math.round(lat*100.0)/100.0);
            saveHistory(rec); return rec;
        }
    }

    public String askDay6(String question) { return String.valueOf(askDay6WithMeta(question).get("answer")); }
}
