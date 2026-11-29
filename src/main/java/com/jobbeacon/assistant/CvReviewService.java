package com.jobbeacon.assistant;

import com.jobbeacon.assistant.dto.AssistantRequest;
import com.jobbeacon.assistant.dto.CvReviewResponse;
import com.jobbeacon.assistant.dto.CvReviewResponse.Gap;
import com.jobbeacon.assistant.dto.CvReviewResponse.Rewrite;
import com.jobbeacon.assistant.dto.CvReviewResponse.Strength;
import com.jobbeacon.assistant.dto.JobMatchResponse.MissingSkill;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Advice on adapting the user's CV to a job. Every strength and rewrite cites a CV passage, and is dropped unless that
 * passage is really in the CV; gaps are limited to the skills the match found missing.
 */
@Service
@RequiredArgsConstructor
public class CvReviewService {

    static final String TOOL = "cv-review";
    static final int MAX_STRENGTHS = 4;
    static final int MAX_REWRITES = 4;
    static final int MAX_KEYWORDS = 8;

    private final AssistantContextLoader contextLoader;
    private final AssistantGenerator generator;

    record Draft(String summary, List<DraftStrength> strengths, List<DraftGap> gaps, List<DraftRewrite> rewrites,
                 List<String> keywords) {
    }

    record DraftStrength(String point, String evidence) {
    }

    record DraftGap(String skill, String advice) {
    }

    record DraftRewrite(String section, String original, String suggested, String reason) {
    }

    public CvReviewResponse review(UUID userId, UUID jobId, AssistantRequest request) {
        AssistantContext context = contextLoader.load(userId, jobId);
        String language = request.resolvedLanguage();
        return generator.cachedOrGenerate(TOOL, context, language, request.shouldRefresh(), CvReviewResponse.class,
                () -> {
                    Draft draft = generator.generateJson(
                            AssistantPrompts.system(AssistantPrompts.CV_REVIEW, language),
                            AssistantPrompts.user(context),
                            Draft.class);
                    return verify(draft, context, language);
                });
    }

    static CvReviewResponse verify(Draft draft, AssistantContext context, String language) {
        Draft safe = draft == null ? new Draft(null, null, null, null, null) : draft;
        int removed = 0;

        List<Strength> strengths = new ArrayList<>();
        for (DraftStrength strength : orEmpty(safe.strengths())) {
            if (strength == null || isBlank(strength.point()) || strengths.size() == MAX_STRENGTHS) {
                continue;
            }
            if (isBlank(strength.evidence()) || !context.quotes().contains(strength.evidence())) {
                removed++;
                continue;
            }
            strengths.add(new Strength(strength.point().strip(), strength.evidence().strip()));
        }

        // Gaps follow the match: one per missing skill the model advised on, in the match's order of demand.
        Map<String, MissingSkill> missing = new LinkedHashMap<>();
        context.match().missingSkills().forEach(skill -> missing.put(key(skill.name()), skill));
        Map<String, String> advice = new LinkedHashMap<>();
        for (DraftGap gap : orEmpty(safe.gaps())) {
            if (gap != null && !isBlank(gap.skill()) && !isBlank(gap.advice()) && missing.containsKey(key(gap.skill()))) {
                advice.putIfAbsent(key(gap.skill()), gap.advice().strip());
            }
        }
        List<Gap> gaps = new ArrayList<>();
        missing.forEach((key, skill) -> {
            if (advice.containsKey(key)) {
                gaps.add(new Gap(skill.name(), skill.demandShare(), advice.get(key)));
            }
        });

        List<Rewrite> rewrites = new ArrayList<>();
        for (DraftRewrite rewrite : orEmpty(safe.rewrites())) {
            if (rewrite == null || isBlank(rewrite.suggested()) || rewrites.size() == MAX_REWRITES) {
                continue;
            }
            if (isBlank(rewrite.original()) || !context.quotes().contains(rewrite.original())) {
                removed++;
                continue;
            }
            String section = "summary".equalsIgnoreCase(rewrite.section()) ? "summary" : "experience";
            rewrites.add(new Rewrite(section, rewrite.original().strip(), rewrite.suggested().strip(),
                    isBlank(rewrite.reason()) ? null : rewrite.reason().strip()));
        }

        // A skill the CV lacks is not a keyword to add: writing it in would misstate the candidate.
        Set<String> keywords = new LinkedHashSet<>();
        for (String keyword : orEmpty(safe.keywords())) {
            if (!isBlank(keyword) && !missing.containsKey(key(keyword)) && keywords.size() < MAX_KEYWORDS) {
                keywords.add(keyword.strip());
            }
        }

        return new CvReviewResponse(context.match(), isBlank(safe.summary()) ? null : safe.summary().strip(),
                strengths, gaps, rewrites, List.copyOf(keywords), removed, language, Instant.now());
    }

    private static String key(String skill) {
        return skill.strip().toLowerCase(Locale.ROOT);
    }

    private static <T> List<T> orEmpty(List<T> values) {
        return values == null ? List.of() : values;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
