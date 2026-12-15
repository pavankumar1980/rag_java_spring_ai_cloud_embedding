package com.rag.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.service.IngestService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * SyncController V6 - SAME DATA in all collections, embed once (2026-12-15).
 *
 * BEFORE (V5): POST /day6/sync called forceSync() 7 times -> same 329 files
 * embedded 7x (7x NVIDIA calls, 7x time, 7x quota).
 *
 * AFTER (V6): POST /day6/sync calls ingestService.syncAllSameData():
 *   1. Embed ONCE into canonical day-6 (parse + chunk + NVIDIA, V4 pipeline)
 *   2. Copy exact vectors (same IDs, same embeddings, same docs/metadata)
 *      from day-6 to day-1..day-5 + day-6-memory via Chroma HTTP GET + ADD.
 *      No NVIDIA call for the other 6 collections.
 *   3. Replicate manifest: day-1/<rel>, day-2/<rel> ... get same hash/ids as day-6/<rel>.
 *
 * Daily use: POST /day6/sync after adding/changing files. Only changed files
 * are re-embedded into day-6 and re-copied. Unchanged files are skipped everywhere.
 * Repair: if day-6 already has data but day-1..day-5 are empty, the same endpoint
 * copies the missing files WITHOUT re-embedding (it diffs manifest vs canonical).
 *
 * Copy to: src/main/java/com/rag/controller/SyncController.java
 */
@RestController
@RequestMapping("/day6")
public class SyncController {
    private static final Logger log = LoggerFactory.getLogger(SyncController.class);
    private final IngestService ingestService;
    private final ObjectMapper mapper = new ObjectMapper();
    private static final List<String> ALL = List.of("day-1","day-2","day-3","day-4","day-5","day-6","day-6-memory");

    @Value("${rag.sync.allow-destructive:false}")
    private boolean allowDestructiveSync;

    public SyncController(IngestService ingestService) { this.ingestService = ingestService; }

    /** Default: sync ALL collections with SAME data, embed once. Use this every time. */
    @PostMapping("/sync")
    public Map<String,Object> syncAll() {
        int before = ingestService.getManifestSize();
        ingestService.syncAllSameData();
        return Map.of("status","SYNC_DONE_SAME_DATA","collections",ALL,
                "tracked_before",before,"tracked_after",ingestService.getManifestSize(),
                "verify","GET /day6/collections - every collection should have the same count");
    }

    @PostMapping("/sync-all")
    public Map<String,Object> syncAllAlias() { return syncAll(); }

    /** Full clean: drop all collections + manifest, then sync-all-same-data from scratch. */
    @PostMapping("/resync")
    public Map<String,Object> resyncAll() {
        requireDestructiveSyncEnabled();
        ingestService.resetAllSameData();
        return Map.of("status","RESYNC_DONE_SAME_DATA","collections",ALL,
                "tracked_after",ingestService.getManifestSize());
    }

    /** Legacy single-collection sync (re-embeds that one collection only). For debugging only. */
    @PostMapping("/sync-single/{collection}")
    public Map<String,Object> syncSingle(@PathVariable String collection) {
        requireKnownCollection(collection);
        int before = ingestService.getManifestSize();
        ingestService.forceSync(collection);
        return Map.of("status","SYNC_DONE_SINGLE","collection",collection,
                "tracked_before",before,"tracked_after",ingestService.getManifestSize());
    }

    @PostMapping("/resync-single/{collection}")
    public Map<String,Object> resyncSingle(@PathVariable String collection) {
        requireDestructiveSyncEnabled();
        requireKnownCollection(collection);
        ingestService.resetCollection(collection);
        ingestService.forceSync(collection);
        return Map.of("status","RESYNC_DONE_SINGLE","collection",collection,"tracked_after",ingestService.getManifestSize());
    }

    @GetMapping("/sync-status")
    public Map<String, Object> status() {
        return Map.of("tracked_files", ingestService.getManifestSize(), "manifest", ingestService.getManifestKeys());
    }

    /** GET /day6/collections - chunk count per collection. All counts should be EQUAL after sync. */
    @GetMapping("/collections")
    public Map<String,Object> collections() {
        Map<String,Object> out = new LinkedHashMap<>();
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String base = null;
            HttpResponse<String> resp = null;
            for (String host : List.of("chroma", "localhost", "127.0.0.1")) {
                try {
                    String b = "http://" + host + ":8000/api/v2/tenants/default_tenant/databases/default_database";
                    HttpRequest req = HttpRequest.newBuilder().uri(URI.create(b + "/collections"))
                            .timeout(Duration.ofSeconds(5)).GET().build();
                    resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                    if (resp.statusCode() == 200) { base = b; break; }
                } catch (Exception ignored) {}
            }
            if (resp == null || resp.statusCode() != 200 || base == null) {
                return Map.of("status","CHROMA_UNREACHABLE");
            }
            JsonNode cols = mapper.readTree(resp.body());
            for (JsonNode c : cols) {
                String id = c.path("id").asText("");
                String name = c.path("name").asText("");
                long count = -1;
                try {
                    HttpRequest cr = HttpRequest.newBuilder().uri(URI.create(base + "/collections/" + id + "/count"))
                            .timeout(Duration.ofSeconds(5)).GET().build();
                    HttpResponse<String> cres = client.send(cr, HttpResponse.BodyHandlers.ofString());
                    count = mapper.readTree(cres.body()).path("count").asLong(-1);
                } catch (Exception ignored) {}
                out.put(name, count);
            }
            out.put("status", "OK");
            return out;
        } catch (Exception e) {
            return Map.of("status","ERROR","error",e.getMessage());
        }
    }

    private void requireKnownCollection(String collection) {
        if (!ALL.contains(collection)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported collection");
        }
    }

    private void requireDestructiveSyncEnabled() {
        if (!allowDestructiveSync) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Destructive sync is disabled; enable rag.sync.allow-destructive explicitly to proceed");
        }
    }
}
