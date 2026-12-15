package com.rag.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.*;

/**
 * DAY 7 - Final Eval across Day 1-6 - FIXED for Docker.
 * FIX: Day2 extends Day1, Day3 extends Day2, Day4 extends Day3, Day5 extends Day4, Day6 extends Day5.
 * So Spring sees 6 beans for type Day1Service. Old constructor used short names day1, day2
 * which do NOT match bean names, so Spring could not disambiguate in Docker (missing -parameters).
 * FIX: @Qualifier("day1Service") etc + param names = bean names.
 */
@Service
public class Day7EvalService {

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

    public record EvalCase(String question, String mustContain) {}

    public Map<String, Object> runEvalAll() {
        List<EvalCase> cases = List.of(
            new EvalCase("What does your doc say about Alibaba and AI?", "Alibaba"),
            new EvalCase("Hi", "Ask me anything"),
            new EvalCase("Tell me about xyzabc not in docs", "don't have this info")
        );
        List<Map<String, Object>> all = new ArrayList<>();
        List<Map<String, Object>> summary = new ArrayList<>();
        for (int day = 1; day <= 6; day++) {
            int pass = 0; double latSum = 0;
            for (EvalCase c : cases) {
                long s = System.currentTimeMillis();
                String ans = "";
                try {
                    ans = switch (day) {
                        case 1 -> day1Service.askDay1(c.question());
                        case 2 -> day2Service.askDay2(c.question());
                        case 3 -> day3Service.askDay3(c.question());
                        case 4 -> String.valueOf(day4Service.askDay4WithMeta(c.question()).get("answer"));
                        case 5 -> String.valueOf(day5Service.askDay5WithMeta(c.question()).get("answer"));
                        case 6 -> String.valueOf(day6Service.askDay6WithMeta(c.question()).get("answer"));
                        default -> "";
                    };
                } catch (Exception e) { ans = "ERROR: " + e.getMessage(); }
                double lat = (System.currentTimeMillis() - s) / 1000.0; latSum += lat;
                boolean ok = ans.toLowerCase().contains(c.mustContain().toLowerCase());
                if (ok) pass++;
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("day", day); r.put("question", c.question()); r.put("must_contain", c.mustContain());
                r.put("result", ok ? "PASS" : "FAIL"); r.put("latency_sec", Math.round(lat*100.0)/100.0);
                r.put("answer", ans.substring(0, Math.min(500, ans.length())));
                all.add(r);
                System.out.println((ok ? "PASS" : "FAIL") + " | Day " + day + " | " + c.question());
            }
            Map<String, Object> sum = new LinkedHashMap<>();
            sum.put("day", day); sum.put("pass", pass); sum.put("total", cases.size());
            sum.put("score", pass + "/" + cases.size());
            sum.put("avg_latency_sec", Math.round((latSum / cases.size())*100.0)/100.0);
            summary.add(sum);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", summary);
        out.put("results", all);
        out.put("day6_metrics", day6Service.getMetrics());
        try { mapper.writerWithDefaultPrettyPrinter().writeValue(new File("eval_day7_results.json"), out); } catch (Exception e) { System.out.println("Eval save failed: " + e.getMessage()); }
        return out;
    }
}
