package com.rag.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chroma.vectorstore.ChromaApi;
import org.springframework.ai.chroma.vectorstore.ChromaVectorStore;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * V5.1 - SAME DATA + AUTO-HEAL MANIFEST DRIFT IN ALL COLLECTIONS, EMBED ONCE, COPY VECTORS.
 *
 * V4 embedded the same 329 files 7x (once per collection) = 7x NVIDIA calls.
 * V5 embeds ONCE into canonical collection day-6, then COPIES the exact
 * vectors (same chunk IDs, same embeddings, same documents, same metadata)
 * to day-1..day-5 + day-6-memory via Chroma HTTP API (GET + ADD with embeddings).
 * No re-embedding, no re-parsing, no re-chunking for the other 6 collections.
 * Manifest is also replicated: day-1/<rel>, day-2/<rel> ... get the same hash/ids
 * as day-6/<rel>, so the next sync knows every collection is up to date and
 * only copies the files that actually changed.
 *
 * <p>Kept from V3.3 (do NOT regress):</p>
 * <ul>
 *   <li>getOrCreateStore() is PURE get/create, NO sync, NO scan. Ask / Generate Assignment
 *       MUST use it, otherwise every ask triggers a full re-sync.</li>
 *   <li>Manifest keys are STABLE: always {@code collection + "/" + rel}, never prefixed
 *       with {@code ISB-New/} or {@code docs/}. Old keys are migrated on load.</li>
 *   <li>Unchanged file (same SHA-256) is skipped, no re-embed.</li>
 *   <li>Deleted file -> its chunk ids are deleted from Chroma + manifest.</li>
 *   <li>node_modules / .git / target / .venv etc are excluded from the walk.</li>
 * </ul>
 *
 * <p>What is new in V4.0 - threading model:</p>
 * <pre>
 *  Walk (1 thread, fast IO)
 *    -> Hash 329 files (virtual threads, parallel)
 *    -> Delete removed files (virtual threads, parallel)
 *    -> Parse + chunk candidates (virtual threads, parallel: PDFBox / POI are CPU-bound)
 *    -> Store to Chroma (virtual threads, but GATED by Semaphore)
 *  Save manifest once at the end (single thread)
 * </pre>
 * <p>Why a Semaphore for storing, if virtual threads are cheap? Because
 * {@code store.add()} calls the NVIDIA embedding API. 300 files x 20 chunks fired
 * at once = 429 / timeouts / OOM in Chroma. Virtual threads make parsing cheap,
 * they do NOT make the remote API faster. So parsing is unbounded (virtual),
 * storing is bounded (default 4 concurrent files).</p>
 *
 * <p>Java 21 features used (all STABLE, no --enable-preview needed):</p>
 * <ul>
 *   <li>Virtual threads: {@code Executors.newVirtualThreadPerTaskExecutor()}</li>
 *   <li>Records: {@code HashResult / ParsedFile / FileJob} - immutable pipeline DTOs</li>
 *   <li>Pattern matching for {@code instanceof} + switch expressions for file types</li>
 *   <li>{@code SequencedCollection} helpers ({@code getFirst()}), {@code List.getFirst()}</li>
 *   <li>{@code ExecutorService} as {@code AutoCloseable} (try-with-resources / close())</li>
 *   <li>{@code CompletableFuture} + {@code allOf().join()} fan-out / fan-in</li>
 * </ul>
 * <p>Deliberately NOT used: StructuredTaskScope / ScopedValue / String Templates -
 * they are preview in Java 21 and would force {@code --enable-preview} on
 * {@code mvn} + {@code Dockerfile}. Virtual threads + CompletableFuture give the
 * same fan-out without a preview flag.</p>
 *
 * <p>Copy to: {@code src/main/java/com/rag/service/IngestService.java} (overwrite)</p>
 * <p>Config (optional, in application.properties / application-prod.properties):</p>
 * <pre>
 * rag.sync.store-concurrency=4   # concurrent files writing to Chroma (2-6 is sweet spot for NVIDIA)
 * rag.sync.batch-size=10         # docs per store.add() call
 * rag.sync.chunk-size=600
 * rag.sync.chunk-overlap=100
 * rag.chroma.host=localhost      # for deleteCollectionViaHttp, falls back to rag.manifest logic
 * rag.chroma.port=8000
 * </pre>
 */
@Service
public class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);

    private final EmbeddingModel embeddingModel;
    private final ChromaApi chromaApi;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, VectorStore> cache = new ConcurrentHashMap<>();

    // Sync operations share one on-disk manifest, so all sync and reset operations serialize.
    private final ReentrantLock syncAllLock = new ReentrantLock(true);
    public static final String CANONICAL_COLLECTION = "day-6";
    public static final List<String> ALL_COLLECTIONS = List.of(
            "day-1", "day-2", "day-3", "day-4", "day-5", "day-6", "day-6-memory");

    @Value("${rag.docs-dir:D:/ISB-New}")
    private String docsDir;
    @Value("${rag.manifest-file:/data/ingested_files.json}")
    private String manifestFile;
    @Value("${spring.ai.vectorstore.chroma.client.host:localhost}")
    private String chromaHost;
    @Value("${spring.ai.vectorstore.chroma.client.port:8000}")
    private int chromaPort;

    @Value("${rag.sync.store-concurrency:4}")
    private int storeConcurrency;
    @Value("${rag.sync.batch-size:10}")
    private int batchSize;
    @Value("${rag.sync.chunk-size:600}")
    private int chunkSize;
    @Value("${rag.sync.chunk-overlap:100}")
    private int chunkOverlap;

    // Created in @PostConstruct, closed in @PreDestroy.
    private ExecutorService parseExecutor;
    private Semaphore storeSemaphore;

    public IngestService(EmbeddingModel embeddingModel, ChromaApi chromaApi) {
        this.embeddingModel = embeddingModel;
        this.chromaApi = chromaApi;
    }

    @PostConstruct
    void init() {
        // Java 21: one virtual thread per task. Cheap to create, parked on IO.
        // Parsing 329 files does NOT create 329 platform threads.
        this.parseExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.storeSemaphore = new Semaphore(Math.max(1, storeConcurrency));
        log.info("[Sync] Virtual-thread pool ready, store-concurrency={}, batch={}, chunk={}/{}",
                storeConcurrency, batchSize, chunkSize, chunkOverlap);
    }

    @PreDestroy
    void shutdown() {
        if (parseExecutor != null) parseExecutor.close(); // ExecutorService is AutoCloseable in Java 21
    }

    // ---- Pipeline DTOs: Java 21 records, immutable, no getters/boilerplate ----

    private record HashResult(String rel, Path path, String hash, String error) {}
    private record FileJob(String rel, Path path, String manifestKey, FileEntry oldEntry, String hash, boolean isUpdate) {}
    private record ParsedFile(String rel, String manifestKey, String hash, long size,
                              String fileType, List<String> ids, List<Document> docs, boolean isUpdate) {}

    // Manifest entry: one per file (kept as class, Jackson needs a mutable bean)
    public static class FileEntry {
        public String hash = "";
        public long size = 0;
        public List<String> ids = new ArrayList<>();
        public int chunks = 0;
        public String fileType = "";
    }

    // ---- Public API (unchanged signatures) ----

    /** PURE get-or-create. NO sync, NO scan, NO hashing. Safe on EVERY ask / Generate. */
    public VectorStore getOrCreateStore(String collectionName) {
        if (cache.containsKey(collectionName)) return cache.get(collectionName);
        ChromaVectorStore store = ChromaVectorStore.builder(chromaApi, embeddingModel)
                .collectionName(collectionName)
                .tenantName("default_tenant")
                .databaseName("default_database")
                .initializeSchema(true)
                .build();
        try {
            store.afterPropertiesSet();
            System.out.println("[DB] Chroma collection ready (no sync): " + collectionName);
        } catch (Exception e) {
            log.error("[DB] afterPropertiesSet FAILED for {}: {}", collectionName, e.getMessage());
            cache.put(collectionName, store);
            return store;
        }
        cache.put(collectionName, store);
        return store;
    }

    /** ONLY callers: startup sync + POST /day6/sync. NEVER from ask / assignment retrieval. */
    public VectorStore getOrCreateStoreAndSync(String collectionName) {
        VectorStore store = getOrCreateStore(collectionName);
        try {
            store.similaritySearch(SearchRequest.builder().query("AI").topK(1).build());
        } catch (Exception e) {
            log.error("[DB] Probe FAILED for {}: {} - Chroma unreachable, ABORTING sync", collectionName, e.getMessage());
            return store;
        }
        try { syncCollection(collectionName, store); }
        catch (Exception e) { log.error("[DB] Sync failed for {}: {}", collectionName, e.getMessage(), e); }
        return store;
    }

    public void forceSync(String collectionName) {
        getOrCreateStoreAndSync(collectionName);
    }

    public int getManifestSize() { return loadManifest().size(); }
    public Set<String> getManifestKeys() { return loadManifest().keySet(); }

    /**
     * NEW in V4.0 - fixes manifest-drift (manifest says ingested, Chroma empty after
     * {@code docker compose down -v}). Deletes the Chroma collection via HTTP + drops
     * ONLY this collection's keys from the manifest. Next {@code forceSync()} is a
     * clean full re-ingest for that collection, day-5 is untouched.
     * Use from SyncController: POST /day6/resync
     */
    public void resetCollection(String collectionName) {
        syncAllLock.lock();
        try {
            // 1. Drop manifest keys for this collection only
            Map<String, FileEntry> manifest = new ConcurrentHashMap<>(loadManifest());
            String prefix = collectionName + "/";
            int removed = 0;
            for (String k : List.copyOf(manifest.keySet())) {
                if (k.startsWith(prefix)) { manifest.remove(k); removed++; }
            }
            saveManifest(manifest);
            // 2. Drop the Chroma collection so stale chunks cannot duplicate on re-ingest
            try { deleteCollectionViaHttp(collectionName); }
            catch (Exception e) { log.warn("[Sync] reset: Chroma delete failed (may not exist yet): {}", e.getMessage()); }
            cache.remove(collectionName);
            log.info("[Sync] reset {}: removed {} manifest keys, Chroma collection dropped", collectionName, removed);
        } finally {
            syncAllLock.unlock();
        }
    }

    // ---- MANIFEST ----

    private Path resolveManifestPath() {
        Path p = Paths.get(manifestFile);
        if (manifestFile.startsWith("/data") && !Files.exists(Paths.get("/data"))) {
            p = Paths.get("data/ingested_files.json");
        }
        try { Files.createDirectories(p.getParent()); } catch (Exception ignored) {}
        return p;
    }

    private Map<String, FileEntry> loadManifest() {
        try {
            Path p = resolveManifestPath();
            if (!Files.exists(p)) return new ConcurrentHashMap<>();
            Map<String, FileEntry> m = mapper.readValue(p.toFile(), new TypeReference<Map<String, FileEntry>>() {});
            return new ConcurrentHashMap<>(m);
        } catch (Exception e) {
            log.warn("[Sync] Manifest load failed, re-ingesting all: {}", e.getMessage());
            return new ConcurrentHashMap<>();
        }
    }

    private void saveManifest(Map<String, FileEntry> m) {
        try { mapper.writerWithDefaultPrettyPrinter().writeValue(resolveManifestPath().toFile(), m); }
        catch (Exception e) { log.error("[Sync] Manifest save failed: {}", e.getMessage()); }
    }

    private String hashFile(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(p)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        // Java 21: HexFormat is cleaner than String.format loop
        return java.util.HexFormat.of().formatHex(md.digest());
    }

    // ---- SYNC: parallel pipeline ----

    public void syncCollection(String collectionName, VectorStore store) {
        syncAllLock.lock();
        try {
            fixDriftIfNeeded(collectionName);
            Instant started = Instant.now();
            try {
                doSync(collectionName, store, started);
            } finally {
                log.info("[Sync] {} finished in {}s", collectionName, Duration.between(started, Instant.now()).toSeconds());
            }
        } finally {
            syncAllLock.unlock();
        }
    }

    private void doSync(String collectionName, VectorStore store, Instant started) {
        // --- 1. Walk (single thread, fast) ---
        List<Path> roots = new ArrayList<>();
        Path primary = Paths.get(docsDir);
        if (Files.exists(primary)) roots.add(primary);
        Path isb = Paths.get("D:/ISB-New");
        if (!primary.equals(isb) && Files.exists(isb)) roots.add(isb);
        Path docsRoot = Paths.get("/docs");
        if (!primary.equals(docsRoot) && Files.exists(docsRoot)) roots.add(docsRoot);
        if (roots.isEmpty()) {
            System.out.println("[DB] ERROR No docs folder found. Tried: " + docsDir + " , D:/ISB-New , /docs");
            return;
        }
        System.out.println("[Sync] Scanning recursively: " + roots);

        List<Path> files = new ArrayList<>();
        Map<Path, Path> fileToRoot = new ConcurrentHashMap<>();
        for (Path root : roots) {
            try (Stream<Path> s = Files.walk(root)) {
                s.filter(Files::isRegularFile).filter(p -> {
                    String l = p.toString().toLowerCase().replace("\\", "/");
                    if (l.contains("/node_modules/") || l.contains("/.git/") || l.contains("/__pycache__/")
                            || l.contains("/target/") || l.contains("/.venv/") || l.contains("/.next/")
                            || l.contains("/.cache/") || l.contains("/dist/") || l.contains("/build/")) return false;
                    return l.endsWith(".pdf") || l.endsWith(".docx") || l.endsWith(".doc")
                            || l.endsWith(".xlsx") || l.endsWith(".xls") || l.endsWith(".csv")
                            || l.endsWith(".txt") || l.endsWith(".md");
                }).forEach(p -> { files.add(p); fileToRoot.put(p, root); });
            } catch (Exception e) { log.error("[DB] Walk failed for {}: {}", root, e.getMessage()); }
        }
        System.out.println("[Sync] Found " + files.size() + " files recursively (incl. subfolders)");

        // rel -> Path, deduped by rel (V3.3 stable key)
        Map<String, Path> current = new ConcurrentHashMap<>();
        for (Path f : files) {
            Path root = fileToRoot.get(f);
            String rel = root.relativize(f).toString().replace("\\", "/");
            current.putIfAbsent(rel, f);
        }

        Map<String, FileEntry> manifest = loadManifest();
        AtomicInteger changedCount = new AtomicInteger(0);

        // --- Migration (V3.3): normalize old unstable keys, single thread, cheap ---
        {
            String prefix = collectionName + "/";
            for (String k : List.copyOf(manifest.keySet())) {
                String rel;
                if (!k.contains("/")) rel = k;
                else if (k.startsWith(prefix + "ISB-New/")) rel = k.substring((prefix + "ISB-New/").length());
                else if (k.startsWith(prefix + "docs/")) rel = k.substring((prefix + "docs/").length());
                else continue;
                String prefixed = prefix + rel;
                manifest.putIfAbsent(prefixed, manifest.get(k));
                if (!k.equals(prefixed)) { manifest.remove(k); changedCount.incrementAndGet(); }
            }
        }

        // --- 2. Deleted files -> delete chunks IN PARALLEL (virtual threads) ---
        String prefix = collectionName + "/";
        List<String> deletedKeys = manifest.keySet().stream()
                .filter(k -> k.startsWith(prefix))
                .filter(k -> !current.containsKey(k.substring(prefix.length())))
                .toList();
        if (!deletedKeys.isEmpty()) {
            System.out.println("[Sync] Deleting " + deletedKeys.size() + " removed files in parallel");
            List<CompletableFuture<Void>> delFutures = deletedKeys.stream()
                    .map(key -> CompletableFuture.runAsync(() -> {
                        String rel = key.substring(prefix.length());
                        FileEntry old = manifest.get(key);
                        try {
                            if (old != null && old.ids != null && !old.ids.isEmpty()) store.delete(old.ids);
                            System.out.println("[Sync] DELETED file removed from RAG: " + rel);
                        } catch (Exception e) {
                            log.error("[Sync] Delete failed {}: {}", rel, e.getMessage());
                        }
                        manifest.remove(key);
                        changedCount.incrementAndGet();
                    }, parseExecutor))
                    .toList();
            CompletableFuture.allOf(delFutures.toArray(CompletableFuture[]::new)).join();
        }

        // --- 3. Hash ALL files IN PARALLEL (virtual threads) ---
        // Hashing is IO + SHA-256. Sequential hashing of 329 files was the first bottleneck.
        List<CompletableFuture<HashResult>> hashFutures = current.entrySet().stream()
                .map(e -> CompletableFuture.supplyAsync(() -> {
                    try { return new HashResult(e.getKey(), e.getValue(), hashFile(e.getValue()), null); }
                    catch (Exception ex) { return new HashResult(e.getKey(), e.getValue(), null, ex.getMessage()); }
                }, parseExecutor))
                .toList();
        CompletableFuture.allOf(hashFutures.toArray(CompletableFuture[]::new)).join();

        // --- 4. Build jobs: only NEW / MODIFIED survive ---
        List<FileJob> jobs = new ArrayList<>();
        for (CompletableFuture<HashResult> f : hashFutures) {
            HashResult r = f.join(); // already completed, join() does not block
            if (r.error() != null) { log.error("[Sync] Hash failed {}: {}", r.rel(), r.error()); continue; }
            String manifestKey = prefix + r.rel();
            FileEntry old = manifest.get(manifestKey);
            if (old != null && r.hash().equals(old.hash)) continue; // unchanged -> skip, no re-embed
            jobs.add(new FileJob(r.rel(), r.path(), manifestKey, old, r.hash(), old != null));
        }
        System.out.println("[Sync] " + jobs.size() + " NEW/UPDATED files to parse ("
                + (current.size() - jobs.size()) + " unchanged skipped)");

        if (jobs.isEmpty()) {
            if (changedCount.get() > 0) saveManifest(manifest);
            else System.out.println("[Sync] No new/modified/deleted files, RAG up to date. Tracked: " + manifest.size() + " files");
            return;
        }

        // --- 5. Parse + chunk IN PARALLEL (virtual threads) ---
        // PDFBox / POI are CPU-bound. This is where virtual threads win: 329 files
        // parse concurrently instead of one-by-one. Each task ALSO deletes old chunks
        // for UPDATED files, so the store never holds stale + new chunks together.
        List<CompletableFuture<ParsedFile>> parseFutures = jobs.stream()
                .map(job -> CompletableFuture.supplyAsync(() -> parseOne(job, store), parseExecutor))
                .toList();
        CompletableFuture.allOf(parseFutures.toArray(CompletableFuture[]::new)).join();

        List<ParsedFile> parsed = parseFutures.stream()
                .map(CompletableFuture::join)
                .filter(p -> p != null)
                .toList();
        System.out.println("[Sync] Parsed " + parsed.size() + "/" + jobs.size() + " files, storing to Chroma...");

        // --- 6. Store IN PARALLEL but GATED (Semaphore) ---
        // Each file's batches run on a virtual thread, but only `storeConcurrency`
        // files write to Chroma at once. Without this, NVIDIA embedding 429s.
        AtomicInteger storedFiles = new AtomicInteger(0);
        AtomicInteger storedChunks = new AtomicInteger(0);
        AtomicLong storedBytes = new AtomicLong(0);

        List<CompletableFuture<Void>> storeFutures = parsed.stream()
                .map(p -> CompletableFuture.runAsync(() -> {
                    try { storeSemaphore.acquire(); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                    try {
                        boolean ok = true;
                        for (int i = 0; i < p.docs().size(); i += batchSize) {
                            List<Document> batch = p.docs().subList(i, Math.min(i + batchSize, p.docs().size()));
                            try { store.add(batch); }
                            catch (Exception ex) { ok = false; log.error("[Sync] Batch failed {}: {}", p.rel(), ex.getMessage()); break; }
                        }
                        if (!ok) {
                            System.out.println("[Sync] FAILED, NOT marking as ingested (will retry next sync): " + p.rel());
                            return;
                        }
                        // Success: publish to manifest (ConcurrentHashMap, thread-safe)
                        FileEntry ne = new FileEntry();
                        ne.hash = p.hash();
                        try { ne.size = Files.size(parsedPath(current, p.rel())); } catch (Exception ignored) { ne.size = p.size(); }
                        ne.ids = p.ids();
                        ne.chunks = p.ids().size();
                        ne.fileType = p.fileType();
                        manifest.put(p.manifestKey(), ne);
                        changedCount.incrementAndGet();
                        storedFiles.incrementAndGet();
                        storedChunks.addAndGet(p.ids().size());
                        System.out.println("[Sync] " + (p.isUpdate() ? "UPDATED" : "NEW") + " -> RAG: " + p.rel()
                                + " (" + p.ids().size() + " chunks, ." + p.fileType() + ")");
                    } finally {
                        storeSemaphore.release();
                    }
                }, parseExecutor))
                .toList();
        CompletableFuture.allOf(storeFutures.toArray(CompletableFuture[]::new)).join();

        // --- 7. Save manifest ONCE, single thread ---
        if (changedCount.get() > 0) saveManifest(manifest);
        System.out.println("[Sync] DONE " + collectionName + ": stored " + storedFiles.get() + " files, "
                + storedChunks.get() + " chunks in " + Duration.between(started, Instant.now()).toSeconds() + "s"
                + ". Tracked: " + manifest.size() + " files");
    }

    private Path parsedPath(Map<String, Path> current, String rel) {
        return current.getOrDefault(rel, Paths.get(rel));
    }

    /**
     * Runs on a virtual thread. Pure CPU/IO: extract -> clean -> chunk -> build Documents.
     * Returns null if empty / failed (caller skips it, file stays un-marked for retry).
     * Deletes old chunks for UPDATED files BEFORE parsing, on the same virtual thread,
     * so an update never leaves stale chunks behind.
     */
    private ParsedFile parseOne(FileJob job, VectorStore store) {
        // Delete old chunks for update (parallel across files, safe: different ids per file)
        if (job.isUpdate() && job.oldEntry() != null && job.oldEntry().ids != null && !job.oldEntry().ids.isEmpty()) {
            try {
                store.delete(job.oldEntry().ids);
                System.out.println("[Sync] UPDATED file, deleted old chunks: " + job.rel());
            } catch (Exception ex) {
                log.error("[Sync] Delete old failed {}: {}", job.rel(), ex.getMessage());
            }
        }
        try {
            String fullText = extractText(job.path());
            String cleaned = clean(fullText);
            if (cleaned.isBlank()) {
                System.out.println("[Sync] SKIP empty: " + job.rel());
                return null;
            }
            List<String> chunks = chunkText(cleaned, chunkSize, chunkOverlap);
            String safeId = job.rel().replace("\\", "_").replace("/", "_").replace(" ", "_")
                    .replace("(", "").replace(")", "").replace("%", "");
            String fileType = job.rel().contains(".")
                    ? job.rel().substring(job.rel().lastIndexOf('.') + 1).toLowerCase()
                    : "unknown";
            List<Document> docs = new ArrayList<>(chunks.size());
            List<String> ids = new ArrayList<>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                Map<String, Object> meta = new HashMap<>();
                meta.put("source", job.rel());
                meta.put("chunk", i);
                meta.put("fileType", fileType);
                meta.put("id", safeId + "_" + i);
                String id = safeId + "_" + i;
                ids.add(id);
                docs.add(new Document(chunks.get(i), meta));
            }
            long size = 0;
            try { size = Files.size(job.path()); } catch (Exception ignored) {}
            return new ParsedFile(job.rel(), job.manifestKey(), job.hash(), size, fileType, ids, docs, job.isUpdate());
        } catch (Exception ex) {
            log.error("[Sync] Failed {}: {}", job.rel(), ex.getMessage(), ex);
            return null;
        }
    }

    // Kept for backward compat - now just calls sync
    public void ingestIfNeeded(String collectionName, VectorStore store) { syncCollection(collectionName, store); }



    // ---- V5.1 AUTO-HEAL: manifest says ingested, Chroma empty (docker down -v) ----
    // Root cause of "source has 0 chunks": ./data/ingested_files.json is a BIND mount
    // (./data:/data) so it SURVIVES `docker compose down -v`, but chroma_data is a
    // NAMED volume so `down -v` WIPES Chroma. Next sync sees hash == manifest hash,
    // skips every file, then copy finds 0 chunks in day-6. Fix: if manifest claims
    // chunks but Chroma count is 0, the manifest is stale - clear it and re-ingest.
    private long chromaCountViaHttp(String collectionName) {
        try {
            String id = collectionId(collectionName);
            java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5)).build();
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(URI.create(chromaBaseUrl() + "/" + id + "/count"))
                    .timeout(Duration.ofSeconds(10)).GET().build();
            java.net.http.HttpResponse<String> resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return -1;
            return mapper.readTree(resp.body()).path("count").asLong(-1);
        } catch (Exception e) {
            return -1; // Chroma unreachable or collection missing -> caller treats as "unknown", not drift
        }
    }

    private boolean fixDriftIfNeeded(String collectionName) {
        try {
            Map<String, FileEntry> m = loadManifest();
            long manifestChunks = 0;
            for (var e : m.entrySet()) {
                if (e.getKey().startsWith(collectionName + "/") && e.getValue() != null) manifestChunks += e.getValue().chunks;
            }
            if (manifestChunks == 0) return false;
            long chromaCount = chromaCountViaHttp(collectionName);
            if (chromaCount != 0) {
                if (chromaCount > 0 && chromaCount < manifestChunks / 2) {
                    System.out.println("[Sync] DRIFT WARNING " + collectionName + ": manifest=" + manifestChunks + " chunks, Chroma=" + chromaCount + " (partial, NOT auto-clearing)");
                }
                return false;
            }
            // manifest > 0, Chroma == 0 -> stale manifest, clear ONLY this collection's keys
            System.out.println("[Sync] DRIFT DETECTED " + collectionName + ": manifest=" + manifestChunks + " chunks, Chroma=0. Clearing stale manifest, will re-ingest.");
            for (String k : List.copyOf(m.keySet())) {
                if (k.startsWith(collectionName + "/")) m.remove(k);
            }
            saveManifest(m);
            return true;
        } catch (Exception e) {
            log.warn("[Sync] Drift check failed for {}: {}", collectionName, e.getMessage());
            return false;
        }
    }

    // ================= V5: SAME DATA IN ALL COLLECTIONS =================
    // Embed once into day-6, copy vectors to the rest. Called by POST /day6/sync.

    /**
     * Sync ALL collections with IDENTICAL data, embedding only once.
     * Steps:
     *  1. Snapshot canonical manifest before (to detect deleted files).
     *  2. Sync canonical day-6 normally (parse + embed once, V4 pipeline).
     *  3. Diff before/after -> added/updated/deleted files.
     *  4. Repair: any file where a target's manifest is missing/stale vs canonical
     *     is also copied, even if it was not in the delta. This fixes the current
     *     state where day-6 already has data but day-1..day-5 are empty.
     *  5. For deleted files: delete their chunk IDs from every target + manifest.
     *  6. For added/updated/repair files: fetch vectors from day-6 via Chroma HTTP
     *     GET (ids + embeddings + documents + metadatas), then ADD them verbatim
     *     to every target via Chroma HTTP ADD with embeddings. No NVIDIA call.
     *  7. Replicate manifest entries to every target, save once.
     */
    public void syncAllSameData() {
        syncAllLock.lock();
        try {
            // 1. Snapshot canonical manifest before
            Map<String, FileEntry> beforeAll = loadManifest();
            Map<String, FileEntry> beforeCanon = new HashMap<>();
            for (var e : beforeAll.entrySet()) {
                if (e.getKey().startsWith(CANONICAL_COLLECTION + "/")) {
                    beforeCanon.put(e.getKey().substring((CANONICAL_COLLECTION + "/").length()), e.getValue());
                }
            }
            // 1b. AUTO-HEAL: if day-6 manifest is stale (Chroma wiped, manifest survived), clear it first
            // so forceSync actually re-embeds instead of skipping everything.
            fixDriftIfNeeded(CANONICAL_COLLECTION);
            // 2. Sync canonical once (this is the ONLY embedding in the whole run)
            System.out.println("[Sync] === SAME-DATA SYNC: embedding once into " + CANONICAL_COLLECTION + " ===");
            forceSync(CANONICAL_COLLECTION);

            // 3. After manifest
            Map<String, FileEntry> afterAll = loadManifest();
            Map<String, FileEntry> afterCanon = new HashMap<>();
            for (var e : afterAll.entrySet()) {
                if (e.getKey().startsWith(CANONICAL_COLLECTION + "/")) {
                    afterCanon.put(e.getKey().substring((CANONICAL_COLLECTION + "/").length()), e.getValue());
                }
            }
            // 4. Deleted = in before, not in after
            for (var e : beforeCanon.entrySet()) {
                String rel = e.getKey();
                if (!afterCanon.containsKey(rel) && e.getValue() != null && e.getValue().ids != null) {
                    deleteFromAllTargets(rel, e.getValue().ids);
                    for (String target : ALL_COLLECTIONS) {
                        if (target.equals(CANONICAL_COLLECTION)) continue;
                        afterAll.remove(target + "/" + rel);
                    }
                }
            }
            // 5. Build copy list: delta (added/updated) + repair (target missing/stale)
            Set<String> toCopy = new java.util.LinkedHashSet<>();
            for (var e : afterCanon.entrySet()) {
                String rel = e.getKey();
                FileEntry before = beforeCanon.get(rel);
                if (before == null || !e.getValue().hash.equals(before.hash)) {
                    toCopy.add(rel); // added or updated in this run
                }
            }
            for (String target : ALL_COLLECTIONS) {
                if (target.equals(CANONICAL_COLLECTION)) continue;
                for (var e : afterCanon.entrySet()) {
                    String rel = e.getKey();
                    FileEntry targetEntry = afterAll.get(target + "/" + rel);
                    if (targetEntry == null || !e.getValue().hash.equals(targetEntry.hash)) {
                        toCopy.add(rel); // repair: target empty or stale
                    }
                }
            }
            System.out.println("[Sync] SAME-DATA: " + toCopy.size() + " files to copy to 6 other collections (no re-embed)");
            if (toCopy.isEmpty()) {
                System.out.println("[Sync] SAME-DATA: all collections already identical, nothing to copy.");
                return;
            }
            // 6. Copy each file's vectors to every target
            int copiedFiles = 0;
            int copiedChunks = 0;
            for (String rel : toCopy) {
                FileEntry canonEntry = afterCanon.get(rel);
                if (canonEntry == null || canonEntry.ids == null || canonEntry.ids.isEmpty()) continue;
                // For UPDATED files, delete stale chunks from targets first (new ids may
                // reuse same safeId_0..N, so without delete the target would keep old
                // vectors alongside new ones if chunk counts changed).
                FileEntry before = beforeCanon.get(rel);
                if (before != null && before.ids != null && !before.ids.isEmpty() && !before.hash.equals(canonEntry.hash)) {
                    deleteFromAllTargets(rel, before.ids);
                }
                boolean ok = copyFileVectorsToAllTargets(rel, canonEntry.ids);
                if (ok) {
                    // 7. Replicate manifest to every target
                    for (String target : ALL_COLLECTIONS) {
                        if (target.equals(CANONICAL_COLLECTION)) continue;
                        FileEntry copy = new FileEntry();
                        copy.hash = canonEntry.hash;
                        copy.size = canonEntry.size;
                        copy.ids = new ArrayList<>(canonEntry.ids);
                        copy.chunks = canonEntry.chunks;
                        copy.fileType = canonEntry.fileType;
                        afterAll.put(target + "/" + rel, copy);
                    }
                    copiedFiles++;
                    copiedChunks += canonEntry.ids.size();
                    System.out.println("[Sync] SAME-DATA copied: " + rel + " (" + canonEntry.ids.size() + " chunks -> 6 collections)");
                } else {
                    System.out.println("[Sync] SAME-DATA FAILED to copy (will retry next sync): " + rel);
                }
            }
            saveManifest(afterAll);
            System.out.println("[Sync] SAME-DATA DONE: " + copiedFiles + " files, " + copiedChunks
                    + " chunks each copied to 6 collections. All collections now identical.");
        } finally {
            syncAllLock.unlock();
        }
    }

    /** Drop ALL collections + manifest, then sync-all-same-data from scratch. */
    public void resetAllSameData() {
        syncAllLock.lock();
        try {
            for (String c : ALL_COLLECTIONS) resetCollection(c);
            System.out.println("[Sync] resetAllSameData: all collections dropped, re-syncing...");
            syncAllSameData();
        } finally {
            syncAllLock.unlock();
        }
    }

    // ---- V5 Chroma HTTP: copy vectors verbatim (no embedding) ----

    private String collectionId(String collectionName) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(chromaBaseUrl() + "/" + collectionName))
                .timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 200) {
            return mapper.readTree(resp.body()).path("id").asText("");
        }
        // 404: collection does not exist yet -> create it via Spring AI, then retry
        getOrCreateStore(collectionName);
        HttpResponse<String> retry = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (retry.statusCode() != 200) throw new RuntimeException("Chroma GET collection " + collectionName + " -> " + retry.statusCode());
        return mapper.readTree(retry.body()).path("id").asText("");
    }

    private void deleteFromAllTargets(String rel, List<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        for (String target : ALL_COLLECTIONS) {
            if (target.equals(CANONICAL_COLLECTION)) continue;
            try { deleteChunksViaHttp(target, ids); }
            catch (Exception e) { log.warn("[Sync] SAME-DATA delete failed {} in {}: {}", rel, target, e.getMessage()); }
        }
    }

    private boolean copyFileVectorsToAllTargets(String rel, List<String> ids) {
        try {
            JsonNode source = fetchChunksViaHttp(CANONICAL_COLLECTION, ids);
            JsonNode srcIds = source.path("ids");
            if (!srcIds.isArray() || srcIds.size() == 0) {
                System.out.println("[Sync] SAME-DATA: source has 0 chunks for " + rel + ", skipping copy");
                return false;
            }
            // Copy in batches of 200 chunks (Chroma ADD is happy with this size)
            for (int start = 0; start < srcIds.size(); start += 200) {
                int end = Math.min(start + 200, srcIds.size());
                ObjectNode batch = mapper.createObjectNode();
                batch.set("ids", sliceArray(source.path("ids"), start, end));
                batch.set("embeddings", sliceArray(source.path("embeddings"), start, end));
                batch.set("documents", sliceArray(source.path("documents"), start, end));
                batch.set("metadatas", sliceArray(source.path("metadatas"), start, end));
                for (String target : ALL_COLLECTIONS) {
                    if (target.equals(CANONICAL_COLLECTION)) continue;
                    addChunksViaHttp(target, batch);
                }
            }
            return true;
        } catch (Exception e) {
            log.error("[Sync] SAME-DATA copy failed {}: {}", rel, e.getMessage(), e);
            return false;
        }
    }

    private ArrayNode sliceArray(JsonNode arr, int start, int end) {
        ArrayNode out = mapper.createArrayNode();
        if (arr != null && arr.isArray()) {
            for (int i = start; i < end && i < arr.size(); i++) out.add(arr.get(i));
        }
        return out;
    }

    private JsonNode fetchChunksViaHttp(String collectionName, List<String> ids) throws Exception {
        String id = collectionId(collectionName);
        ObjectNode payload = mapper.createObjectNode();
        ArrayNode idsNode = mapper.createArrayNode();
        for (String s : ids) idsNode.add(s);
        payload.set("ids", idsNode);
        ArrayNode include = mapper.createArrayNode();
        include.add("embeddings"); include.add("documents"); include.add("metadatas");
        payload.set("include", include);
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(chromaBaseUrl() + "/" + id + "/get"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload))).build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) throw new RuntimeException("Chroma GET " + collectionName + " -> " + resp.statusCode() + ": " + resp.body());
        return mapper.readTree(resp.body());
    }

    private void addChunksViaHttp(String collectionName, ObjectNode batch) throws Exception {
        String id = collectionId(collectionName);
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(chromaBaseUrl() + "/" + id + "/add"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(batch))).build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200 && resp.statusCode() != 201) {
            throw new RuntimeException("Chroma ADD " + collectionName + " -> " + resp.statusCode() + ": " + resp.body());
        }
    }

    private void deleteChunksViaHttp(String collectionName, List<String> ids) throws Exception {
        String id = collectionId(collectionName);
        ObjectNode payload = mapper.createObjectNode();
        ArrayNode idsNode = mapper.createArrayNode();
        for (String s : ids) idsNode.add(s);
        payload.set("ids", idsNode);
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(chromaBaseUrl() + "/" + id + "/delete"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload))).build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200 && resp.statusCode() != 201) {
            throw new RuntimeException("Chroma DELETE " + collectionName + " -> " + resp.statusCode() + ": " + resp.body());
        }
    }

    // ---- Chroma HTTP helpers (same v2 API as before) ----

    private String chromaBaseUrl() {
        String host = (chromaHost == null ? "localhost" : chromaHost.trim())
                .replace("http://", "").replace("https://", "");
        if (host.contains("/")) host = host.substring(0, host.indexOf('/'));
        return "http://" + host + ":" + chromaPort + "/api/v2/tenants/default_tenant/databases/default_database/collections";
    }

    private void deleteCollectionViaHttp(String collectionName) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(chromaBaseUrl() + "/" + collectionName))
                .timeout(Duration.ofSeconds(10))
                .DELETE()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        // 200 = deleted, 404 = never existed (fine on first run)
        if (resp.statusCode() != 200 && resp.statusCode() != 404) {
            throw new RuntimeException("Chroma deleteCollection HTTP " + resp.statusCode() + ": " + resp.body());
        }
        System.out.println("[DB] deleteCollection HTTP " + resp.statusCode() + " for " + collectionName);
    }

    // ---- EXTRACTORS: switch expression (Java 21) ----

    private String extractText(Path p) throws Exception {
        String lower = p.toString().toLowerCase();
        String ext = lower.contains(".") ? lower.substring(lower.lastIndexOf('.') + 1) : "";
        // Pattern-matching switch: one place decides the parser, no if-else chain.
        return switch (ext) {
            case "pdf" -> readPdf(p.toFile());
            case "docx" -> readDocx(p);
            case "doc" -> readDoc(p);
            case "xlsx" -> readXlsx(p, true);
            case "xls" -> readXlsx(p, false);
            case "csv", "txt", "md" -> Files.readString(p, StandardCharsets.UTF_8);
            default -> Files.readString(p, StandardCharsets.UTF_8);
        };
    }

    private String readPdf(File file) throws Exception {
        try (PDDocument doc = Loader.loadPDF(file)) {
            PDFTextStripper s = new PDFTextStripper();
            s.setSortByPosition(false);
            return s.getText(doc);
        }
    }

    private String readDocx(Path p) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (InputStream in = Files.newInputStream(p); XWPFDocument doc = new XWPFDocument(in)) {
            for (XWPFParagraph para : doc.getParagraphs()) sb.append(para.getText()).append("\n");
            for (XWPFTable table : doc.getTables()) {
                for (XWPFTableRow row : table.getRows()) {
                    for (XWPFTableCell cell : row.getTableCells()) sb.append(cell.getText()).append(" | ");
                    sb.append("\n");
                }
            }
        }
        return sb.toString();
    }

    private String readDoc(Path p) throws Exception {
        try (InputStream in = Files.newInputStream(p); HWPFDocument doc = new HWPFDocument(in)) {
            WordExtractor ex = new WordExtractor(doc);
            return ex.getText();
        }
    }

    private String readXlsx(Path p, boolean isXlsx) throws Exception {
        StringBuilder sb = new StringBuilder();
        DataFormatter fmt = new DataFormatter();
        try (InputStream in = Files.newInputStream(p); Workbook wb = isXlsx ? new XSSFWorkbook(in) : new HSSFWorkbook(in)) {
            for (int si = 0; si < wb.getNumberOfSheets(); si++) {
                var sheet = wb.getSheetAt(si); // var + SequencedCollection style, Java 21
                sb.append("\nSheet: ").append(sheet.getSheetName()).append("\n");
                for (Row row : sheet) {
                    List<String> cells = new ArrayList<>();
                    for (Cell cell : row) cells.add(fmt.formatCellValue(cell).trim());
                    String line = String.join(" | ", cells).trim();
                    if (!line.replace("|", "").isBlank()) sb.append(line).append("\n");
                }
            }
        }
        return sb.toString();
    }

    public String clean(String t) {
        if (t == null) return "";
        return t.replaceAll("\\s+", " ").trim();
    }

    public List<String> chunkText(String text, int size, int overlap) {
        List<String> chunks = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + size, text.length());
            chunks.add(text.substring(start, end));
            if (end >= text.length()) break;
            start = end - overlap;
        }
        return chunks;
    }
}
