package com.rag.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.*;

/**
 * DAY 4 EVAL - FIXED for Docker: @Qualifier for Day4Service.
 * Day5 extends Day4, Day6 extends Day5, so without @Qualifier Spring sees multiple beans for Day4Service.
 */
@Service
public class EvalService {

    private final Day4Service day4Service;
    private final ObjectMapper mapper = new ObjectMapper();

    public EvalService(@Qualifier("day4Service") Day4Service day4Service) {
        this.day4Service = day4Service;
    }

    public record EvalCase(String question, String mustContain) {}

    public Map<String, Object> runEval() {
        List<EvalCase> cases = List.of(
                new EvalCase("What does your doc say about Alibaba and AI?", "Alibaba"),
                new EvalCase("What does your doc say about China AI?", "China"),
                new EvalCase("What is stock price of Tesla today?", "don't have this info"),
                new EvalCase("Hi", "Ask me anything"),
                new EvalCase("What does your doc say about fintech?", "fintech"),
                new EvalCase("What does your doc say about artificial intelligence?", "intelligence"),
                new EvalCase("What does your doc say about data?", "data"),
                new EvalCase("What does your doc say about credit?", "credit"),
                new EvalCase("What does your doc say about business?", "business"),
                new EvalCase("Tell me about xyzabc not in docs", "don't have this info")
        );
        List<Map<String, Object>> results = new ArrayList<>();
        int pass = 0;
        for (EvalCase c : cases) {
            Map<String, Object> meta = day4Service.askDay4WithMeta(c.question());
            String answer = String.valueOf(meta.get("answer"));
            boolean ok = answer.toLowerCase().contains(c.mustContain().toLowerCase());
            if (ok) pass++;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("question", c.question());
            r.put("must_contain", c.mustContain());
            r.put("answer", answer.substring(0, Math.min(500, answer.length())));
            r.put("result", ok ? "PASS" : "FAIL");
            r.put("status", meta.get("status"));
            results.add(r);
            System.out.println((ok ? "PASS" : "FAIL") + " | " + c.question());
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", cases.size());
        summary.put("pass", pass);
        summary.put("fail", cases.size() - pass);
        summary.put("score", pass + "/" + cases.size());
        summary.put("results", results);
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(new File("eval_results.json"), summary);
        } catch (Exception e) {
            System.out.println("Eval save failed: " + e.getMessage());
        }
        return summary;
    }
}
