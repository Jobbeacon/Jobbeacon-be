package com.jobbeacon.service;

import com.jobbeacon.entity.Skill;

import java.util.List;
import java.util.Map;
import java.util.Set;

public interface SkillResolutionService {

    /**
     * Resolves every raw skill, creating skills/aliases as needed. Same as
     * {@code resolveSkillMap(rawSkills, Integer.MAX_VALUE)} without the keys.
     */
    Set<Skill> resolveSkills(List<String> rawSkills);

    /**
     * Resolves raw skill names: exact {@code normalized_name}/alias match first, otherwise
     * embedding + LLM classification (alias of an existing skill or a new skill).
     *
     * @param rawSkills     raw names; blank and duplicate (after normalization) entries are skipped
     * @param maxNewLookups max number of skills allowed to take the embedding + LLM path; the
     *                      others without an exact match are skipped (nothing created, no Gemini call)
     * @return resolved skills keyed by {@code SkillUtils.normalizeSkill(raw)}; raws that could not be
     * resolved have no key. Skills are managed by the caller's persistence context when called
     * inside a transaction.
     */
    default Map<String, Skill> resolveSkillMap(List<String> rawSkills, int maxNewLookups) {
        return resolveSkillMap(rawSkills, maxNewLookups, true);
    }

    /**
     * Same as {@link #resolveSkillMap(List, int)}; with {@code allowCreate = false} no new skill is
     * ever created: a raw that is neither an existing skill/alias nor classified by the LLM as an
     * alias of an existing skill is skipped. Aliases may still be created.
     */
    Map<String, Skill> resolveSkillMap(List<String> rawSkills, int maxNewLookups, boolean allowCreate);

    /**
     * For crawled postings: like {@link #resolveSkills}, but Gemini is not waited for. A raw name that needs Gemini
     * while it cannot be used, or fails, is returned in {@link JobSkills#pending()} and nothing is created for it (a
     * skill made without its embedding would never be matched with its aliases), so that it can be resolved later.
     */
    JobSkills resolveJobSkills(List<String> rawSkills);

    /**
     * @param skills      the skills found
     * @param pending     raw names to resolve later
     * @param unavailable Gemini could not be used now for some of them (as opposed to failing for another reason)
     */
    record JobSkills(Set<Skill> skills, List<String> pending, boolean unavailable) {
    }
}
