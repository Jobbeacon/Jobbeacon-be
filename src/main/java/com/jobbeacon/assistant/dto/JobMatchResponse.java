package com.jobbeacon.assistant.dto;

import java.util.List;

/**
 * How a CV fits a job, computed without any LLM so the same CV and job always give the same answer.
 *
 * @param score           0-100: 75% skills, 25% experience; null when the job lists no skills
 * @param skillScore      0-1: exact skills count by the CV's confidence (at least 0.5), close ones count 0.5
 * @param experienceScore 0-1: months the CV has over months the job asks for; 1 when the job states none
 * @param demandScope     "category" when demand shares are among jobs of the same category, "all" otherwise
 */
public record JobMatchResponse(
        Integer score,
        Double skillScore,
        double experienceScore,
        List<MatchedSkill> matchedSkills,
        List<RelatedSkill> relatedSkills,
        List<MissingSkill> missingSkills,
        Integer requiredMonths,
        int haveMonths,
        String demandScope
) {

    public record MatchedSkill(String name, Double confidence, Integer experienceMonths) {
    }

    /** The job asks for {@code required}; the CV has {@code have}, which is close to it. */
    public record RelatedSkill(String required, String have, double similarity) {
    }

    /** @param demandShare share of comparable jobs asking for it (0-1), to tell which gap matters most */
    public record MissingSkill(String name, double demandShare) {
    }
}
