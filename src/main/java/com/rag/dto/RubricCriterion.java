package com.rag.dto;

/**
 * One rubric row parsed from rubric screenshot.
 * Copy to: src/main/java/com/rag/dto/RubricCriterion.java
 *
 * Maps to pipeline Step 2: Multimodal Rubric Extraction.
 * Vision LLM must return JSON in this shape:
 *   {"criterion_name": "...", "max_points": 5,
 *    "exceeds_criteria": "...", "meets_criteria": "...", "below_criteria": "..."}
 */
public record RubricCriterion(
        String criterionName,
        Double maxPoints,
        String exceedsCriteria,
        String meetsCriteria,
        String belowCriteria
) {
    public RubricCriterion {
        if (criterionName == null) criterionName = "";
        if (maxPoints == null) maxPoints = 0.0;
        if (exceedsCriteria == null) exceedsCriteria = "";
        if (meetsCriteria == null) meetsCriteria = "";
        if (belowCriteria == null) belowCriteria = "";
    }
}
