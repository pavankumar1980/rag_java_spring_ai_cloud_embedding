package com.rag.dto;

import java.util.List;

public record AskResponse(String answer, List<String> sources, int relevantCount, int attempts, String route, String status) {}
