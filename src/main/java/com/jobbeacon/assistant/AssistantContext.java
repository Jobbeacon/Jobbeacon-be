package com.jobbeacon.assistant;

import com.jobbeacon.assistant.dto.JobMatchResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Everything a job assistant prompt needs, prepared once per request.
 *
 * @param jobText    the job, shortened for the prompt
 * @param cvText     the CV, shortened for the prompt
 * @param quotes     the CV's full text, to verify what the model claims to quote from it
 * @param jobSkills  names of the skills the job asks for
 * @param cvVersion  changes whenever the CV is re-uploaded, so cached answers for an old CV are not reused
 */
record AssistantContext(
        UUID userId,
        UUID jobId,
        String jobTitle,
        List<String> jobSkills,
        String jobText,
        String cvText,
        CvQuotes quotes,
        JobMatchResponse match,
        Instant cvVersion) {
}
