package com.rag.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.service.NvidiaEmbeddingModel;
import org.springframework.ai.chroma.vectorstore.ChromaApi;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;

/**
 * FIXES:
 * 1. Chroma 1.x uses a Rust frontend that only speaks HTTP/1.1.
 *    Java's default HttpClient negotiates HTTP/2 -> Chroma rejects with "Invalid HTTP request".
 *    Force HTTP/1.1 for ALL RestClient calls (Chroma + NVIDIA).
 * 2. Spring AI 1.0.0+ ChromaApi has NO 1-arg constructor.
 *    Required: ChromaApi(String baseUrl, RestClient.Builder restClientBuilder, ObjectMapper objectMapper)
 */
@Configuration
public class AiConfig {

    @Bean
    @Primary
    public RestClient.Builder restClientBuilder() {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        return RestClient.builder()
                .requestFactory(new JdkClientHttpRequestFactory(httpClient));
    }

    @Bean
    public RestClient restClient(RestClient.Builder restClientBuilder) {
        return restClientBuilder.build();
    }

    @Bean
    @Primary
    public EmbeddingModel nvidiaEmbeddingModel(
            RestClient restClient,
            @Value("${spring.ai.openai.api-key:}") String apiKey,
            @Value("${rag.embedding-model:nvidia/nemotron-3.5-embed-8b}") String model,
            @Value("${rag.embedding-dimensions:1024}") int dimensions,
            @Value("${rag.embedding-url:https://integrate.api.nvidia.com/v1/embeddings}") String embedUrl) {
        return new NvidiaEmbeddingModel(restClient, apiKey, model, dimensions, embedUrl);
    }

    @Bean
    public ChromaApi chromaApi(
            @Value("${spring.ai.vectorstore.chroma.client.host:http://127.0.0.1}") String host,
            @Value("${spring.ai.vectorstore.chroma.client.port:8000}") int port,
            RestClient.Builder restClientBuilder,
            ObjectMapper objectMapper) {
        String baseUrl = host.endsWith("/") ? host.substring(0, host.length() - 1) : host;
        return new ChromaApi(baseUrl + ":" + port, restClientBuilder, objectMapper);
    }
}
