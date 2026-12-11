package com.rag.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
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

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Shared ingest - Chroma version, same as Python ingest_if_needed().
 * ONE Chroma DB (http://127.0.0.1:8000), only collection name changes per day: day-1, day-2, day-3, day-4, day-5
 * Chunk 600 chars, 100 overlap, clean with regex. Batch add 10 at a time.
 * FIX for Chroma 1.x + Spring AI 1.0.3:
 *  - Spring AI 1.0.0 passed collection NAME as ID to upsert, Chroma 1.x requires UUIDv4 -> 400 error.
 *    1.0.3 resolves NAME -> UUID in afterPropertiesSet().
 *  - When you build a store manually with builder().build(), Spring does NOT call afterPropertiesSet()
 *    automatically (only for Spring beans). So we call it explicitly here.
 */
@Service
public class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);

    private final EmbeddingModel embeddingModel;
    private final ChromaApi chromaApi;
    private final Map<String, VectorStore> cache = new ConcurrentHashMap<>();

    @Value("${rag.docs-dir:D:/ISB-New}")
    private String docsDir;

    public IngestService(EmbeddingModel embeddingModel, ChromaApi chromaApi) {
        this.embeddingModel = embeddingModel;
        this.chromaApi = chromaApi;
    }

    public VectorStore getOrCreateStore(String collectionName) {
        if (cache.containsKey(collectionName)) return cache.get(collectionName);

        ChromaVectorStore store = ChromaVectorStore.builder(chromaApi, embeddingModel)
                .collectionName(collectionName)
                .tenantName("default_tenant")
                .databaseName("default_database")
                .initializeSchema(true)
                .build();

        // FIX: manually trigger init - resolves collection NAME -> UUID, creates collection if missing.
        // Without this, collectionId stays as "day-5" and Chroma 1.x rejects upsert with
        // "Collection ID is not a valid UUIDv4".
        try {
            store.afterPropertiesSet();
            System.out.println("[DB] Chroma collection ready: " + collectionName);
        } catch (Exception e) {
            log.warn("[DB] afterPropertiesSet failed for {}: {}", collectionName, e.getMessage());
        }

        // If Chroma already has docs, skip ingest
        try {
            List<Document> probe = store.similaritySearch(SearchRequest.builder().query("AI").topK(1).build());
            if (!probe.isEmpty()) {
                System.out.println("[DB] " + collectionName + " already in Chroma, skipping ingest");
                cache.put(collectionName, store);
                return store;
            }
        } catch (Exception e) {
            log.warn("[DB] Probe failed, will ingest: {}", e.getMessage());
        }
        try {
            ingestIfNeeded(collectionName, store);
        } catch (Exception e) {
            log.error("[DB] Ingest failed for {}", collectionName, e);
        }
        cache.put(collectionName, store);
        return store;
    }

    public synchronized void ingestIfNeeded(String collectionName, VectorStore store) {
        Path docsPath = Paths.get(docsDir);
        if (!Files.exists(docsPath)) {
            System.out.println("[DB] ERROR: Folder not found: " + docsDir);
            return;
        }
        List<Path> pdfs = new ArrayList<>();
        try (Stream<Path> s = Files.walk(docsPath)) {
            s.filter(p -> p.toString().toLowerCase().endsWith(".pdf")).forEach(pdfs::add);
        } catch (Exception e) {
            log.error("[DB] Walk failed: {}", e.getMessage());
            return;
        }
        System.out.println("[DB] Found " + pdfs.size() + " PDFs");
        if (pdfs.isEmpty()) return;

        Map<String, Integer> folderCounts = new TreeMap<>();
        for (Path p : pdfs) {
            String folder = docsPath.relativize(p).getParent() == null ? "." : docsPath.relativize(p).getParent().toString();
            folderCounts.put(folder, folderCounts.getOrDefault(folder, 0) + 1);
        }
        folderCounts.forEach((k, v) -> System.out.println("  - " + k + " : " + v + " PDFs"));

        List<Document> allDocs = new ArrayList<>();
        for (Path pdf : pdfs) {
            try {
                String cleaned = clean(readPdfText(pdf));
                if (cleaned.isBlank()) continue;
                List<String> chunks = chunkText(cleaned, 600, 100);
                String rel = docsPath.relativize(pdf).toString().replace("\\", "/");
                String safeId = rel.replace("\\", "_").replace("/", "_").replace(" ", "_").replace("(", "").replace(")", "").replace("%", "");
                for (int i = 0; i < chunks.size(); i++) {
                    Map<String, Object> meta = new HashMap<>();
                    meta.put("source", rel);
                    meta.put("chunk", i);
                    meta.put("id", safeId + "_" + i);
                    allDocs.add(new Document(chunks.get(i), meta));
                }
                System.out.println("[DB] " + rel + " -> " + chunks.size() + " chunks");
            } catch (Exception e) {
                log.error("[DB] Failed {}: {}", pdf, e.getMessage());
            }
        }
        // Batch add 10 at a time like Python - each batch = 1 NVIDIA embed call
        for (int i = 0; i < allDocs.size(); i += 10) {
            List<Document> batch = allDocs.subList(i, Math.min(i + 10, allDocs.size()));
            try {
                store.add(batch);
                System.out.println("  Batch " + (i / 10 + 1) + "...");
            } catch (Exception e) {
                log.error("[DB] Batch {} failed, skipping {} docs", (i / 10 + 1), batch.size(), e);
            }
        }
        System.out.println("[DB] Done. Total in " + collectionName + ": " + allDocs.size());
    }

    private String readPdfText(Path pdf) throws IOException {
        try (PDDocument document = Loader.loadPDF(pdf.toFile())) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(false);
            return stripper.getText(document);
        }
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
