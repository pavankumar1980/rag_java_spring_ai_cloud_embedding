package com.rag;

import com.rag.service.IngestService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.vectorstore.chroma.autoconfigure.ChromaVectorStoreAutoConfiguration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * RagJavaApplication V2 - optional non-blocking startup sync.
 *
 * BEFORE: no startup sync at all. After `docker compose down -v`, ALL collections
 * stayed empty until someone manually POSTed /day6/sync. That is why a fresh
 * deploy showed 0 docs even though the code was "correct".
 *
 * AFTER: if rag.sync-on-startup=true, sync day-6 in a background virtual thread
 * AFTER Tomcat is up. It does NOT block startup - app is usable in ~2s, sync
 * finishes in background and logs [Sync] DONE. Default false so restarts stay fast.
 * For a full first fill (day-1..day-6), still POST /day6/sync once - startup only
 * fills day-6 (the production tab) to avoid 7x embedding cost on every restart.
 *
 * Copy to: src/main/java/com/rag/RagJavaApplication.java
 * In application-prod.properties (Docker):
 *   rag.sync-on-startup=true
 * In application.properties (standalone, you sync manually):
 *   rag.sync-on-startup=false
 */
@SpringBootApplication(exclude = { OpenAiEmbeddingAutoConfiguration.class, ChromaVectorStoreAutoConfiguration.class })
public class RagJavaApplication implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(RagJavaApplication.class);
    private final IngestService ingestService;

    @Value("${rag.sync-on-startup:false}")
    private boolean syncOnStartup;

    public RagJavaApplication(IngestService ingestService) {
        this.ingestService = ingestService;
    }

    public static void main(String[] args) {
        SpringApplication.run(RagJavaApplication.class, args);
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!syncOnStartup) {
            log.info("[Startup] sync-on-startup=false, skipping auto-sync. POST /day6/sync to fill collections.");
            return;
        }
        // A standalone virtual thread avoids ExecutorService.close() waiting for the sync.
        Thread.startVirtualThread(() -> {
            try {
                log.info("[Startup] Background sync starting for day-6 (day-6-memory next)...");
                ingestService.forceSync("day-6");
                ingestService.forceSync("day-6-memory");
                log.info("[Startup] Background sync DONE for day-6 + day-6-memory.");
            } catch (Exception e) {
                log.error("[Startup] Background sync failed: {}", e.getMessage(), e);
            }
        });
    }
}
