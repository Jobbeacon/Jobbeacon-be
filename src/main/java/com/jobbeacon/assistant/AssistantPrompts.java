package com.jobbeacon.assistant;

import com.jobbeacon.assistant.dto.JobMatchResponse;
import java.util.stream.Collectors;

/** System prompts and the shared user prompt of the job assistant tools. */
final class AssistantPrompts {

    private static final String SHARED_RULES = """
            Ground rules:
            - Write every text field in %s.
            - Use only facts that appear in the CANDIDATE CV. Never invent employers, job titles, dates, degrees, \
            tools, numbers or achievements. Where a figure would help but the CV has none, write a placeholder \
            such as [số liệu] or [metric] for the candidate to fill in.
            - Whenever a field asks for a passage of the CV, copy it character for character from the CANDIDATE CV \
            (a phrase or a sentence, at least a few words). If no passage fits, use null. Never paraphrase it.
            - The MATCH section was computed by the system and is correct: do not recompute or contradict it.
            - Return only JSON matching the schema, without comments.
            """;

    static final String INTERVIEW_QUESTIONS = """
            You are the hiring manager for the JOB below, preparing to interview the candidate whose CV is given.
            Write 10 interview questions:
            - 4 "technical" questions, each about one of the job's required skills: put that skill in "skill", \
            spelled exactly as in the job's required skills. Ask about at least one MISSING skill if there is one.
            - 4 "behavioral" questions (answerable with the STAR method), drawn from the candidate's experience \
            when possible.
            - 2 "role" questions about the position, the team or the company.
            For each question, "what_they_look_for" says in one or two sentences what a strong answer shows, and \
            "answer_outline" gives the candidate 2 to 4 short sentences on how to answer from their own CV; when the \
            CV has nothing relevant, say what to prepare instead.

            JSON schema:
            {"questions": [{"type": "technical|behavioral|role", "question": "string", \
            "what_they_look_for": "string", "answer_outline": "string", "skill": "string or null", \
            "based_on_cv": "passage of the CV or null"}]}

            """ + SHARED_RULES;

    static final String CV_REVIEW = """
            You are a career coach. Review the candidate's CV against the JOB and say how to adapt it.
            - "summary": 2 or 3 sentences on how well the CV fits and what to change first.
            - "strengths": up to 4 points the CV should put forward for this job; "evidence" is the CV passage \
            showing each one.
            - "gaps": one entry per MISSING skill listed in MATCH, with "skill" spelled exactly as listed, and \
            concrete "advice": how to learn it, or how to present related experience the CV already has. Do not \
            add skills that are not listed as missing.
            - "rewrites": up to 4 passages of the CV's summary or experience to reword for this job. "original" is \
            the passage, "suggested" the new wording, "reason" why it helps, "section" is "summary" or "experience". \
            "suggested" may only rephrase, reorder and sharpen what "original" already says, using the job's \
            vocabulary, plus placeholders such as [số liệu] for figures the candidate should add. It keeps every \
            figure "original" already has, and must not add tasks, tools, results or titles that "original" does \
            not mention, nor words like "expert".
            - "keywords": up to 8 terms from the job the CV should contain because they are already true of the \
            candidate. Never list a MISSING skill.

            JSON schema:
            {"summary": "string", "strengths": [{"point": "string", "evidence": "passage of the CV or null"}], \
            "gaps": [{"skill": "string", "advice": "string"}], \
            "rewrites": [{"section": "summary|experience", "original": "passage of the CV", \
            "suggested": "string", "reason": "string"}], "keywords": ["string"]}

            """ + SHARED_RULES;

    private AssistantPrompts() {
    }

    static String system(String prompt, String language) {
        return prompt.formatted("en".equals(language) ? "English" : "Vietnamese");
    }

    static String user(AssistantContext context) {
        JobMatchResponse match = context.match();
        String matched = match.matchedSkills().stream().map(JobMatchResponse.MatchedSkill::name)
                .collect(Collectors.joining(", "));
        String related = match.relatedSkills().stream()
                .map(skill -> skill.required() + " (candidate has " + skill.have() + ")")
                .collect(Collectors.joining(", "));
        String missing = match.missingSkills().stream().map(JobMatchResponse.MissingSkill::name)
                .collect(Collectors.joining(", "));
        return """
                JOB
                %s
                CANDIDATE CV
                %s
                MATCH
                Score: %s/100
                Required skills the CV has: %s
                Required skills the CV lacks but has something close to: %s
                MISSING skills: %s
                Experience: job asks for %s, CV has %d months
                """.formatted(
                context.jobText(),
                context.cvText(),
                match.score() == null ? "n/a" : match.score(),
                orNone(matched),
                orNone(related),
                orNone(missing),
                match.requiredMonths() == null ? "none stated" : match.requiredMonths() + " months",
                match.haveMonths());
    }

    private static String orNone(String value) {
        return value.isBlank() ? "none" : value;
    }
}
