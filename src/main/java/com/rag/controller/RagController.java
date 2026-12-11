package com.rag.controller;

import com.rag.dto.AskRequest;
import com.rag.dto.AskResponse;
import com.rag.service.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/")
public class RagController {

    private final Day1Service day1Service;
    private final Day2Service day2Service;
    private final Day3Service day3Service;
    private final Day4Service day4Service;
    private final Day5Service day5Service;
    private final Day6Service day6Service;
    private final Day7EvalService day7EvalService;
    private final EvalService evalService;

    public RagController(
            @Qualifier("day1Service") Day1Service day1Service,
            @Qualifier("day2Service") Day2Service day2Service,
            @Qualifier("day3Service") Day3Service day3Service,
            @Qualifier("day4Service") Day4Service day4Service,
            @Qualifier("day5Service") Day5Service day5Service,
            @Qualifier("day6Service") Day6Service day6Service,
            Day7EvalService day7EvalService,
            EvalService evalService) {
        this.day1Service = day1Service;
        this.day2Service = day2Service;
        this.day3Service = day3Service;
        this.day4Service = day4Service;
        this.day5Service = day5Service;
        this.day6Service = day6Service;
        this.day7EvalService = day7EvalService;
        this.evalService = evalService;
    }

    @PostMapping("/day1/ask")
    public AskResponse day1(@RequestBody AskRequest req) {
        String ans = day1Service.askDay1(req.question());
        return new AskResponse(ans, List.of(), 0, 1, "needs_docs", "OK");
    }

    @PostMapping("/day2/ask")
    public AskResponse day2(@RequestBody AskRequest req) {
        String ans = day2Service.askDay2(req.question());
        return new AskResponse(ans, List.of(), 0, 1, "needs_docs", "OK");
    }

    @PostMapping("/day3/ask")
    public AskResponse day3(@RequestBody AskRequest req) {
        String ans = day3Service.askDay3(req.question());
        return new AskResponse(ans, List.of(), 0, 3, "needs_docs", "OK");
    }

    @PostMapping("/day4/ask")
    public AskResponse day4(@RequestBody AskRequest req) {
        Map<String, Object> meta = day4Service.askDay4WithMeta(req.question());
        @SuppressWarnings("unchecked")
        List<String> sources = (List<String>) meta.getOrDefault("sources", List.of());
        return new AskResponse(
                String.valueOf(meta.get("answer")),
                sources,
                (int) meta.getOrDefault("relevant_count", 0),
                (int) meta.getOrDefault("attempts", 1),
                String.valueOf(meta.getOrDefault("route", "needs_docs")),
                String.valueOf(meta.getOrDefault("status", "OK"))
        );
    }

    @PostMapping("/day5/ask")
    public AskResponse day5(@RequestBody AskRequest req) {
        Map<String, Object> meta = day5Service.askDay5WithMeta(req.question());
        @SuppressWarnings("unchecked")
        List<String> sources = (List<String>) meta.getOrDefault("sources", List.of());
        return new AskResponse(
                String.valueOf(meta.get("answer")),
                sources,
                (int) meta.getOrDefault("relevant_count", 0),
                (int) meta.getOrDefault("attempts", 1),
                String.valueOf(meta.getOrDefault("route", "needs_docs")),
                String.valueOf(meta.getOrDefault("status", "OK"))
        );
    }

    @PostMapping("/day6/ask")
    public AskResponse day6(@RequestBody AskRequest req) {
        Map<String, Object> meta = day6Service.askDay6WithMeta(req.question());
        @SuppressWarnings("unchecked")
        List<String> sources = (List<String>) meta.getOrDefault("sources", List.of());
        return new AskResponse(
                String.valueOf(meta.get("answer")),
                sources,
                (int) meta.getOrDefault("relevant_count", 0),
                (int) meta.getOrDefault("attempts", 1),
                String.valueOf(meta.getOrDefault("route", "needs_docs")),
                String.valueOf(meta.getOrDefault("status", "OK"))
        );
    }

    @GetMapping("/day6/metrics")
    public Map<String, Object> day6Metrics() {
        return day6Service.getMetrics();
    }

    @PostMapping("/eval")
    public Map<String, Object> eval() {
        return evalService.runEval();
    }

    @GetMapping("/day7/eval")
    public Map<String, Object> day7Eval() {
        return day7EvalService.runEvalAll();
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "UP", "service", "rag-java-spring-ai day1-day7");
    }
}
