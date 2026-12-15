package com.rag.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chroma.vectorstore.ChromaApi;
import com.rag.service.NvidiaEmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;


// Copy to: src/main/java/com/rag/config/AiConfig.java (overwrite)
// FIX: Original AiConfig had 3 beans, my earlier overwrites deleted them one by one:
//  1. RestClient -> LlmService needs it (fixed last time)
//  2. EmbeddingModel -> IngestService needs it (this fix)
//  3. ChromaApi -> IngestService needs it
// This version restores ALL 3. Do NOT overwrite with a single-bean version again.
//
// EmbeddingModel here is a small RestClient wrapper around NVIDIA embeddings,
// so it compiles with ONLY spring-ai-core (no OpenAi starter API differences).
// It uses your prod properties:
//   rag.embedding-model=nvidia/nemotron-3.5-embed-8b
//   rag.embedding-dimensions=1024
//   rag.embedding-url=https://integrate.api.nvidia.com/v1/embeddings
//   spring.ai.openai.api-key=${NVIDIA_API_KEY}
@Configuration
public class AiConfig {

    @Value("${spring.ai.vectorstore.chroma.client.host:localhost}")
    private String chromaHost;
    @Value("${spring.ai.vectorstore.chroma.client.port:8000}")
    private int chromaPort;

    @Value("${rag.embedding-model:nvidia/nemotron-3.5-embed-8b}")
    private String embeddingModelName;
    @Value("${rag.embedding-dimensions:1024}")
    private int embeddingDimensions;
    @Value("${rag.embedding-url:https://integrate.api.nvidia.com/v1/embeddings}")
    private String embeddingUrl;
    @Value("${spring.ai.openai.api-key:${NVIDIA_API_KEY:}}")
    private String apiKey;

    @Bean
    public RestClient restClient(RestClient.Builder builder) {
        return builder.build();
    }

    @Bean
    public ChromaApi chromaApi(RestClient.Builder restClientBuilder, ObjectMapper objectMapper) {
        String host = chromaHost.trim().replace("http://", "").replace("https://", "");
        if (host.contains("/")) host = host.substring(0, host.indexOf('/'));
        String baseUrl = "http://" + host + ":" + chromaPort;
        System.out.println("[Config] Chroma baseUrl = " + baseUrl);
        // Spring AI 1.0.3: ChromaApi(String, RestClient.Builder, ObjectMapper)
        return new ChromaApi(baseUrl, restClientBuilder, objectMapper);
    }

    @Bean
    public NvidiaEmbeddingModel embeddingModel(RestClient restClient) {
        System.out.println("[Config] EmbeddingModel = " + embeddingModelName + " dims=" + embeddingDimensions + " url=" + embeddingUrl);
        // Return the SERVICE type, not the interface: Day6Service injects NvidiaEmbeddingModel (concrete),
        // IngestService injects EmbeddingModel (interface). One bean of the concrete type satisfies both.
        // Service constructor order: (RestClient, apiKey, model, dimensions, embedUrl)
        return new NvidiaEmbeddingModel(restClient, apiKey, embeddingModelName, embeddingDimensions, embeddingUrl);
    }

}
