package com.jobbeacon.assistant.dto;

import java.time.Instant;
import java.util.List;

/**
 * Interview questions for one job, tailored to the user's CV.
 *
 * @param unverifiedQuotesRemoved CV passages the model cited but that are not in the CV, dropped before answering
 */
public record InterviewQuestionsResponse(
        JobMatchResponse match,
        List<Question> questions,
        int unverifiedQuotesRemoved,
        String language,
        Instant generatedAt
) {

    /**
     * @param type     technical, behavioral or role
     * @param skill    the required skill a technical question is about, exactly as the job names it; else null
     * @param basedOnCv a passage of the CV the question builds on, verified to be in the CV; else null
     */
    public record Question(
            String type,
            String question,
            String whatTheyLookFor,
            String answerOutline,
            String skill,
            String basedOnCv) {
    }
}
