package com.rag;

import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.vectorstore.chroma.autoconfigure.ChromaVectorStoreAutoConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(exclude = { OpenAiEmbeddingAutoConfiguration.class, ChromaVectorStoreAutoConfiguration.class })
public class RagJavaApplication {
    public static void main(String[] args) {
        SpringApplication.run(RagJavaApplication.class, args);
    }
}
