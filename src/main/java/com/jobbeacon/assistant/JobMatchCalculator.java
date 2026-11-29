package com.jobbeacon.assistant;

import com.jobbeacon.assistant.SkillMatchRepository.Demand;
import com.jobbeacon.assistant.SkillMatchRepository.JobSkillRow;
import com.jobbeacon.assistant.dto.JobMatchResponse;
import com.jobbeacon.assistant.dto.JobMatchResponse.MatchedSkill;
import com.jobbeacon.assistant.dto.JobMatchResponse.MissingSkill;
import com.jobbeacon.assistant.dto.JobMatchResponse.RelatedSkill;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Turns the per-skill rows into the match: a pure function, so the scoring rules are easy to test and to explain. */
final class JobMatchCalculator {

    static final double SKILL_WEIGHT = 0.75;
    static final double EXPERIENCE_WEIGHT = 0.25;
    /** A CV skill close to a required one is worth half an exact one. */
    static final double RELATED_CREDIT = 0.5;
    /** Low extraction confidence still means the CV mentions the skill. */
    static final double MIN_EXACT_CREDIT = 0.5;

    private JobMatchCalculator() {
    }

    /**
     * @param requiredMonths experience the job asks for; null or 0 means none stated (crawled jobs store 0 for both)
     * @param haveMonths     experience on the CV
     */
    static JobMatchResponse calculate(List<JobSkillRow> rows, Demand demand, double relatedMinSimilarity,
                                      Integer requiredMonths, int haveMonths) {
        List<MatchedSkill> matched = new ArrayList<>();
        List<RelatedSkill> related = new ArrayList<>();
        List<MissingSkill> missing = new ArrayList<>();
        double credit = 0;

        for (JobSkillRow row : rows) {
            if (row.inCv()) {
                matched.add(new MatchedSkill(row.name(), row.confidence(), row.experienceMonths()));
                credit += row.confidence() == null ? 1 : Math.max(MIN_EXACT_CREDIT, Math.min(1, row.confidence()));
            } else if (row.relatedSimilarity() != null && row.relatedSimilarity() >= relatedMinSimilarity) {
                related.add(new RelatedSkill(row.name(), row.relatedName(), round(row.relatedSimilarity())));
                credit += RELATED_CREDIT;
            } else {
                missing.add(new MissingSkill(row.name(),
                        round(demand.shareBySkill().getOrDefault(row.skillId(), 0.0))));
            }
        }
        missing.sort(Comparator.comparingDouble(MissingSkill::demandShare).reversed()
                .thenComparing(MissingSkill::name));

        Double skillScore = rows.isEmpty() ? null : round(credit / rows.size());
        boolean statesExperience = requiredMonths != null && requiredMonths > 0;
        double experienceScore = statesExperience ? round(Math.min(1.0, (double) haveMonths / requiredMonths)) : 1.0;
        Integer score = skillScore == null
                ? null
                : (int) Math.round(100 * (SKILL_WEIGHT * skillScore + EXPERIENCE_WEIGHT * experienceScore));

        return new JobMatchResponse(score, skillScore, experienceScore, matched, related, missing,
                statesExperience ? requiredMonths : null, haveMonths, demand.byCategory() ? "category" : "all");
    }

    private static double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }
}
