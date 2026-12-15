package com.rag.dto;

import java.util.List;

/**
 * Assignment generation request - Mode B pipeline input.
 * Copy to: src/main/java/com/rag/dto/AssignmentRequest.java
 *
 * Maps to pipeline Step 1: Interactive / Config Input Gathering.
 * - assignmentPrompt: full assignment prompt text pasted by user
 * - questions: individual questions to answer (if prompt has Q1, Q2...)
 * - wordLimit / pageLimit: respect in drafting, 0 = no limit
 * - targetScore: e.g. 25.0 for 25/25, or 0 if using targetTier only
 * - targetTier: e.g. "Exceeds Expectation" - judge must reach this tier on all criteria
 * - templateName: uploaded template file name, or null/"None" for no template
 * - collectionName: RAG collection to retrieve from, default "day-6" (ISB docs already ingested)
 * - maxIterations: refine loop cap, default 3
 */
public record AssignmentRequest(
        String assignmentPrompt,
        List<String> questions,
        Integer wordLimit,
        Integer pageLimit,
        Double targetScore,
        String targetTier,
        String templateName,
        String collectionName,
        Integer maxIterations
) {
    public AssignmentRequest {
        if (questions == null) questions = List.of();
        if (wordLimit == null) wordLimit = 0;
        if (pageLimit == null) pageLimit = 0;
        if (targetScore == null) targetScore = 0.0;
        if (targetTier == null || targetTier.isBlank()) targetTier = "Exceeds Expectation";
        if (collectionName == null || collectionName.isBlank()) collectionName = "day-6";
        if (maxIterations == null || maxIterations <= 0) maxIterations = 3;
    }

    public String effectivePrompt() {
        if (assignmentPrompt != null && !assignmentPrompt.isBlank()) return assignmentPrompt;
        if (questions != null && !questions.isEmpty()) return String.join("\n", questions);
        return "";
    }
}
