package com.jobbeacon.assistant.dto;

import java.time.Instant;
import java.util.List;

/**
 * How to adapt the user's CV to one job.
 *
 * @param unverifiedQuotesRemoved strengths and rewrites dropped because the CV passage they cite is not in the CV
 */
public record CvReviewResponse(
        JobMatchResponse match,
        String summary,
        List<Strength> strengths,
        List<Gap> gaps,
        List<Rewrite> rewrites,
        List<String> keywords,
        int unverifiedQuotesRemoved,
        String language,
        Instant generatedAt
) {

    /** @param evidence a passage of the CV showing the strength, verified to be in the CV */
    public record Strength(String point, String evidence) {
    }

    /** @param demandShare share of comparable jobs asking for the skill, from the match */
    public record Gap(String skill, double demandShare, String advice) {
    }

    /**
     * @param section  summary or experience
     * @param original a passage of the CV, verified to be in it
     */
    public record Rewrite(String section, String original, String suggested, String reason) {
    }
}
