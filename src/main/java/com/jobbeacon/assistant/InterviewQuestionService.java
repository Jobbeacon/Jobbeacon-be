package com.jobbeacon.assistant;

import com.jobbeacon.assistant.dto.AssistantRequest;
import com.jobbeacon.assistant.dto.InterviewQuestionsResponse;
import com.jobbeacon.assistant.dto.InterviewQuestionsResponse.Question;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Interview questions for a job, tailored to the user's CV, with every quoted CV passage checked. */
@Service
@RequiredArgsConstructor
public class InterviewQuestionService {

    static final String TOOL = "interview-questions";
    static final int MAX_QUESTIONS = 12;
    private static final Set<String> TYPES = Set.of("technical", "behavioral", "role");

    private final AssistantContextLoader contextLoader;
    private final AssistantGenerator generator;

    /** What the model returns, before checking. */
    record Draft(List<DraftQuestion> questions) {
    }

    record DraftQuestion(String type, String question, String whatTheyLookFor, String answerOutline, String skill,
                         String basedOnCv) {
    }

    public InterviewQuestionsResponse questions(UUID userId, UUID jobId, AssistantRequest request) {
        AssistantContext context = contextLoader.load(userId, jobId);
        String language = request.resolvedLanguage();
        return generator.cachedOrGenerate(TOOL, context, language, request.shouldRefresh(),
                InterviewQuestionsResponse.class, () -> {
                    Draft draft = generator.generateJson(
                            AssistantPrompts.system(AssistantPrompts.INTERVIEW_QUESTIONS, language),
                            AssistantPrompts.user(context),
                            Draft.class);
                    return verify(draft, context, language);
                });
    }

    /**
     * Keeps well-formed questions only; a skill must be one the job asks for, and a CV passage must really be in the
     * CV, otherwise it is cleared (and counted) rather than shown.
     */
    static InterviewQuestionsResponse verify(Draft draft, AssistantContext context, String language) {
        Map<String, String> jobSkills = context.jobSkills().stream()
                .collect(Collectors.toMap(skill -> skill.toLowerCase(Locale.ROOT), Function.identity(),
                        (first, second) -> first));
        List<Question> questions = new ArrayList<>();
        int removed = 0;
        for (DraftQuestion draftQuestion : draft == null || draft.questions() == null
                ? List.<DraftQuestion>of() : draft.questions()) {
            if (draftQuestion == null || isBlank(draftQuestion.question()) || questions.size() == MAX_QUESTIONS) {
                continue;
            }
            String type = draftQuestion.type() == null ? "" : draftQuestion.type().toLowerCase(Locale.ROOT);
            // Only a technical question is about one skill; the model tends to tag behavioral ones too.
            String skill = !"technical".equals(type) || draftQuestion.skill() == null
                    ? null : jobSkills.get(draftQuestion.skill().strip().toLowerCase(Locale.ROOT));
            String quote = draftQuestion.basedOnCv();
            if (!isBlank(quote) && !context.quotes().contains(quote)) {
                removed++;
                quote = null;
            }
            questions.add(new Question(
                    TYPES.contains(type) ? type : "role",
                    draftQuestion.question().strip(),
                    strip(draftQuestion.whatTheyLookFor()),
                    strip(draftQuestion.answerOutline()),
                    skill,
                    isBlank(quote) ? null : quote.strip()));
        }
        return new InterviewQuestionsResponse(context.match(), questions, removed, language, Instant.now());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String strip(String value) {
        return isBlank(value) ? null : value.strip();
    }
}
