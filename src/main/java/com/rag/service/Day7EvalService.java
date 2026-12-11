package com.rag.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class Day7EvalService {

    private static final Logger log = LoggerFactory.getLogger(Day7EvalService.class);
    private final Day1Service day1Service;
    private final Day2Service day2Service;
    private final Day3Service day3Service;
    private final Day4Service day4Service;
    private final Day5Service day5Service;
    private final Day6Service day6Service;
    private final ObjectMapper mapper = new ObjectMapper();

    public Day7EvalService(
            @Qualifier("day1Service") Day1Service day1Service,
            @Qualifier("day2Service") Day2Service day2Service,
            @Qualifier("day3Service") Day3Service day3Service,
            @Qualifier("day4Service") Day4Service day4Service,
            @Qualifier("day5Service") Day5Service day5Service,
            @Qualifier("day6Service") Day6Service day6Service) {
        this.day1Service = day1Service;
        this.day2Service = day2Service;
        this.day3Service = day3Service;
        this.day4Service = day4Service;
        this.day5Service = day5Service;
        this.day6Service = day6Service;
    }

    private record EvalCase(String question, String mustContain) {}

    public Map<String, Object> runEvalAll() {
        List<EvalCase> cases = List.of(
                new EvalCase("What does your doc say about Alibaba and AI?", "Alibaba"),
                new EvalCase("Hi", "Ask me anything"),
                new EvalCase("Tell me about xyzabc not in docs", "don't have this info")
        );
        List<Map<String, Object>> results = new ArrayList<>();
        List<Map<String, Object>> summary = new ArrayList<>();

        for (int day = 1; day <= 6; day++) {
            int passed = 0;
            double latencySum = 0;
            for (EvalCase testCase : cases) {
                long startedAt = System.currentTimeMillis();
                String answer;
                try {
                    answer = switch (day) {
                        case 1 -> day1Service.askDay1(testCase.question());
                        case 2 -> day2Service.askDay2(testCase.question());
                        case 3 -> day3Service.askDay3(testCase.question());
                        case 4 -> String.valueOf(day4Service.askDay4WithMeta(testCase.question()).get("answer"));
                        case 5 -> String.valueOf(day5Service.askDay5WithMeta(testCase.question()).get("answer"));
                        case 6 -> String.valueOf(day6Service.askDay6WithMeta(testCase.question()).get("answer"));
                        default -> throw new IllegalStateException("Unsupported evaluation day: " + day);
                    };
                } catch (Exception e) {
                    answer = "ERROR: " + e.getMessage();
                }

                double latency = (System.currentTimeMillis() - startedAt) / 1000.0;
                latencySum += latency;
                boolean passedCase = answer.toLowerCase().contains(testCase.mustContain().toLowerCase());
                if (passedCase) passed++;

                Map<String, Object> result = new LinkedHashMap<>();
                result.put("day", day);
                result.put("question", testCase.question());
                result.put("must_contain", testCase.mustContain());
                result.put("result", passedCase ? "PASS" : "FAIL");
                result.put("latency_sec", Math.round(latency * 100.0) / 100.0);
                result.put("answer", answer.substring(0, Math.min(500, answer.length())));
                results.add(result);
                log.info("{} | Day {} | {}", passedCase ? "PASS" : "FAIL", day, testCase.question());
            }

            Map<String, Object> daySummary = new LinkedHashMap<>();
            daySummary.put("day", day);
            daySummary.put("pass", passed);
            daySummary.put("total", cases.size());
            daySummary.put("score", passed + "/" + cases.size());
            daySummary.put("avg_latency_sec", Math.round((latencySum / cases.size()) * 100.0) / 100.0);
            summary.add(daySummary);
        }

        Map<String, Object> output = new LinkedHashMap<>();
        output.put("summary", summary);
        output.put("results", results);
        output.put("day6_metrics", day6Service.getMetrics());
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(new File("eval_day7_results.json"), output);
        } catch (Exception e) {
            log.warn("Could not save Day 7 evaluation results", e);
        }
        return output;
    }
}
