package com.jobbeacon.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobbeacon.client.GeminiChatClient;
import com.jobbeacon.client.GeminiEmbeddingClient;
import com.jobbeacon.client.GeminiRetryExecutor.GeminiUnavailableException;
import com.jobbeacon.entity.Skill;
import com.jobbeacon.entity.SkillAlias;
import com.jobbeacon.repository.SkillAliasRepository;
import com.jobbeacon.repository.SkillRepository;
import com.jobbeacon.repository.projection.SkillDistance;
import com.jobbeacon.service.SkillResolutionService;
import com.jobbeacon.utils.SkillUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
public class SkillResolutionServiceImpl implements SkillResolutionService {

    public static final String EMBEDDING_TASK_TYPE = "SEMANTIC_SIMILARITY";

    private static final String MATCH_INDEX_FIELD = "match_index";

    private static final String CLASSIFICATION_SYSTEM_PROMPT = """
            You are deduplicating the skill taxonomy of a Vietnamese job platform.
            Skills can be technical (programming languages, frameworks, tools), professional
            (accounting, sales, design, ...) or soft skills, written in Vietnamese or English.

            Task: decide whether the NEW SKILL is exactly the same skill as one of the EXISTING SKILLS,
            only written differently.

            Count as the SAME skill (match):
            - Spelling, spacing, punctuation or suffix variants:
              "ReactJS" = "React.js" = "React", "NodeJS" = "Node.js", "Golang" = "Go", "Team work" = "Teamwork".
            - Abbreviation vs full name: "JS" = "JavaScript", "K8s" = "Kubernetes", "UI/UX" = "UI/UX Design".
            - Version-less name: "Python 3" = "Python", "Angular 17" = "Angular".
            - Vietnamese vs English translation of the same skill:
              "làm việc nhóm" = "teamwork", "giao tiếp" = "communication", "kế toán" = "accounting",
              "tiếng Anh" = "English".
            - Vietnamese wording variants with the same meaning, including missing diacritics:
              "làm việc nhóm" = "làm việc theo nhóm" = "kỹ năng làm việc nhóm" = "lam viec nhom",
              "giải quyết vấn đề" = "kỹ năng giải quyết vấn đề",
              "tin học văn phòng" = "MS Office".
              Generic prefixes such as "kỹ năng", "khả năng", "skill", "kinh nghiệm" do not change the skill.

            NOT the same skill (no match):
            - Related or overlapping technologies: "Java" vs "JavaScript", "React" vs "React Native",
              "SQL" vs "MySQL", "AWS" vs "AWS Lambda", "Spring" vs "Spring Boot".
            - A broader or narrower skill: "Marketing" vs "Digital Marketing", "Excel" vs "tin học văn phòng",
              "tiếng Anh" vs "tiếng Anh giao tiếp", "làm việc nhóm" vs "quản lý nhóm".
            - Opposite or different soft skills: "làm việc nhóm" vs "làm việc độc lập",
              "giao tiếp" vs "thuyết trình", "chịu được áp lực" vs "quản lý thời gian".
            - Skills that share words but differ in meaning: "kế toán thuế" vs "kế toán tổng hợp",
              "thiết kế đồ họa" vs "thiết kế nội thất".

            When unsure, do NOT match: a wrong merge is worse than a duplicate.
            If several existing skills match, choose the one listed first.

            Input: a NEW SKILL and a numbered list of EXISTING SKILLS.
            Respond with JSON only: {"match_index": <number of the matched existing skill, or 0 if none>}
            """;

    private final SkillRepository skillRepository;
    private final SkillAliasRepository skillAliasRepository;
    private final GeminiEmbeddingClient geminiEmbeddingClient;
    private final GeminiChatClient geminiChatClient;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate requiresNewTemplate;

    @Value("${app.skill-resolution.min-similarity:0.7}")
    private double minSimilarity;

    @Value("${app.skill-resolution.top-k:10}")
    private int topK;

    public SkillResolutionServiceImpl(SkillRepository skillRepository,
                                      SkillAliasRepository skillAliasRepository,
                                      GeminiEmbeddingClient geminiEmbeddingClient,
                                      GeminiChatClient geminiChatClient,
                                      ObjectMapper objectMapper,
                                      PlatformTransactionManager transactionManager) {
        this.skillRepository = skillRepository;
        this.skillAliasRepository = skillAliasRepository;
        this.geminiEmbeddingClient = geminiEmbeddingClient;
        this.geminiChatClient = geminiChatClient;
        this.objectMapper = objectMapper;
        this.requiresNewTemplate = new TransactionTemplate(transactionManager);
        this.requiresNewTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public Set<Skill> resolveSkills(List<String> rawSkills) {
        return new HashSet<>(resolveSkillMap(rawSkills, Integer.MAX_VALUE).values());
    }

    /**
     * Not transactional on purpose: no connection is held while calling Gemini. Skills and aliases
     * are created in their own REQUIRES_NEW transactions, then read again in the caller's context.
     */
    @Override
    public JobSkills resolveJobSkills(List<String> rawSkills) {
        Deferral deferral = new Deferral();
        Map<String, Skill> resolved = resolveSkillMap(rawSkills, Integer.MAX_VALUE, true, deferral);
        return new JobSkills(new HashSet<>(resolved.values()), List.copyOf(deferral.pending), deferral.unavailable);
    }

    @Override
    public Map<String, Skill> resolveSkillMap(List<String> rawSkills, int maxNewLookups, boolean allowCreate) {
        return resolveSkillMap(rawSkills, maxNewLookups, allowCreate, null);
    }

    /**
     * Collects the raw names left for later, in the mode where Gemini is not waited for. Once Gemini is found
     * unavailable, the remaining unknown names are left for later without calling it again.
     */
    private static final class Deferral {
        private final List<String> pending = new ArrayList<>();
        private boolean unavailable;
    }

    /** {@code deferral} null: Gemini is waited for, and a skill is created without embedding when it fails. */
    private Map<String, Skill> resolveSkillMap(List<String> rawSkills, int maxNewLookups, boolean allowCreate,
                                               Deferral deferral) {
        Map<String, Skill> resolved = new LinkedHashMap<>();
        if (rawSkills == null || rawSkills.isEmpty()) {
            return resolved;
        }

        Set<String> seen = new HashSet<>();
        int newLookups = 0;
        int skipped = 0;
        for (String rawSkill : rawSkills) {
            String normalized = SkillUtils.normalizeSkill(rawSkill);
            if (normalized == null || normalized.isEmpty() || !seen.add(normalized)) {
                continue;
            }
            String name = rawSkill.trim();
            try {
                Optional<Skill> existing = findByNormalized(normalized);
                if (existing.isPresent()) {
                    resolved.put(normalized, existing.get());
                    continue;
                }
                if (newLookups >= maxNewLookups) {
                    skipped++;
                    continue;
                }
                if (deferral != null && deferral.unavailable) {
                    deferral.pending.add(name);
                    continue;
                }
                newLookups++;
                resolveNewSkill(name, normalized, allowCreate, deferral)
                        .ifPresent(skill -> resolved.put(normalized, skill));
            } catch (Deferred e) {
                deferral.pending.add(name);
                deferral.unavailable |= e.getCause() instanceof GeminiUnavailableException;
            } catch (RuntimeException e) {
                if (deferral != null) {
                    log.warn("[resolveSkillMap] Failed to resolve skill '{}'. Try again later.", name, e);
                    deferral.pending.add(name);
                    continue;
                }
                log.warn("[resolveSkillMap] Failed to resolve skill '{}'. Skip it.", name, e);
            }
        }
        if (skipped > 0) {
            log.info("[resolveSkillMap] Skipped {} unknown skills over the limit of {} new lookups",
                    skipped, maxNewLookups);
        }
        return resolved;
    }

    /** Gemini failed while it is not waited for: the raw name is left for later. */
    private static final class Deferred extends RuntimeException {

        Deferred(RuntimeException cause) {
            super(cause);
        }
    }

    private Optional<Skill> resolveNewSkill(String name, String normalized, boolean allowCreate, Deferral deferral) {
        float[] embedding;
        try {
            embedding = deferral != null
                    ? geminiEmbeddingClient.embedFailFast(name, EMBEDDING_TASK_TYPE)
                    : geminiEmbeddingClient.embed(name, EMBEDDING_TASK_TYPE);
        } catch (RuntimeException e) {
            if (deferral != null) {
                throw new Deferred(e);
            }
            if (!allowCreate) {
                log.warn("[resolveSkill] Failed to embed skill '{}'. Skip it (creation disabled).", name, e);
                return Optional.empty();
            }
            log.error("[resolveSkill] Failed to embed skill '{}'. Create skill without embedding.", name, e);
            return createSkill(name, normalized, null);
        }

        List<SkillDistance> candidates = skillRepository.findNearestSkills(
                embedding, 1.0 - minSimilarity, PageRequest.of(0, topK));
        if (candidates.isEmpty()) {
            if (!allowCreate) {
                log.debug("[resolveSkill] No candidate for '{}'. Skip it (creation disabled).", name);
                return Optional.empty();
            }
            log.debug("[resolveSkill] No candidate for '{}'. Create new skill.", name);
            return createSkill(name, normalized, embedding);
        }

        Optional<Skill> matched = classifyWithLlm(name, candidates, deferral != null);
        if (matched.isPresent()) {
            Skill skill = matched.get();
            log.info("[resolveSkill] '{}' classified as alias of '{}'", name, skill.getName());
            return createAlias(name, normalized, skill);
        }

        if (!allowCreate) {
            log.info("[resolveSkill] '{}' matches no existing skill. Skip it (creation disabled).", name);
            return Optional.empty();
        }
        log.info("[resolveSkill] '{}' classified as new skill", name);
        return createSkill(name, normalized, embedding);
    }

    private Optional<Skill> findByNormalized(String normalized) {
        return skillRepository.findByNormalizedName(normalized)
                .or(() -> skillAliasRepository.findSkillByNormalizedAlias(normalized));
    }

    private Optional<Skill> classifyWithLlm(String name, List<SkillDistance> candidates, boolean deferrable) {
        String prompt = buildClassificationPrompt(name, candidates);
        String response;
        try {
            response = deferrable
                    ? geminiChatClient.generateJsonFailFast(CLASSIFICATION_SYSTEM_PROMPT, prompt)
                    : geminiChatClient.generateJson(CLASSIFICATION_SYSTEM_PROMPT, prompt);
        } catch (RuntimeException e) {
            if (deferrable) {
                // A wrong "new skill" would duplicate an existing one: decide when Gemini answers.
                throw new Deferred(e);
            }
            log.error("[classifyWithLlm] Failed to call LLM for skill '{}'. Treat as new skill.", name, e);
            return Optional.empty();
        }
        log.info("[classifyWithLlm] LLM response for '{}': {}", name, response);

        JsonNode matchIndex;
        try {
            matchIndex = objectMapper.readTree(response).path(MATCH_INDEX_FIELD);
        } catch (Exception e) {
            log.warn("[classifyWithLlm] LLM response for '{}' is not valid JSON: {}", name, response);
            return Optional.empty();
        }

        if (!matchIndex.canConvertToInt()) {
            log.warn("[classifyWithLlm] Invalid LLM response for '{}': {}", name, response);
            return Optional.empty();
        }

        int index = matchIndex.asInt();
        if (index < 0 || index > candidates.size()) {
            log.warn("[classifyWithLlm] LLM returned out-of-range match_index {} for '{}' ({} candidates)",
                    index, name, candidates.size());
            return Optional.empty();
        }
        if (index == 0) {
            return Optional.empty();
        }
        return Optional.of(candidates.get(index - 1).skill());
    }

    private String buildClassificationPrompt(String name, List<SkillDistance> candidates) {
        StringBuilder candidateText = new StringBuilder();
        for (int i = 0; i < candidates.size(); i++) {
            candidateText.append(i + 1).append(". ").append(candidates.get(i).skill().getName()).append('\n');
        }

        return """
                NEW SKILL: %s

                EXISTING SKILLS:
                %s""".formatted(name, candidateText);
    }

    /**
     * Creates the skill in its own transaction; on a concurrent insert of the same normalized name,
     * returns the existing one. The result is read again in the caller's persistence context.
     */
    private Optional<Skill> createSkill(String name, String normalized, float[] embedding) {
        UUID id;
        try {
            id = requiresNewTemplate.execute(status -> {
                Skill skill = new Skill();
                skill.setName(name);
                skill.setNormalizedName(normalized);
                skill.setEmbedding(embedding);
                return skillRepository.saveAndFlush(skill).getId();
            });
        } catch (DataIntegrityViolationException e) {
            log.info("[createSkill] Skill '{}' already created concurrently. Use the existing one.", name);
            return findByNormalized(normalized);
        }
        return skillRepository.findById(id);
    }

    /**
     * Creates the alias in its own transaction and returns the target skill; on a concurrent insert of
     * the same normalized alias, returns the skill that alias points to.
     */
    private Optional<Skill> createAlias(String alias, String normalized, Skill skill) {
        UUID skillId = skill.getId();
        try {
            requiresNewTemplate.executeWithoutResult(status -> {
                SkillAlias skillAlias = new SkillAlias();
                skillAlias.setAlias(alias);
                skillAlias.setNormalizedAlias(normalized);
                skillAlias.setSkill(skillRepository.getReferenceById(skillId));
                skillAliasRepository.saveAndFlush(skillAlias);
            });
        } catch (DataIntegrityViolationException e) {
            log.info("[createAlias] Alias '{}' already created concurrently. Use the existing one.", alias);
            return findByNormalized(normalized);
        }
        return Optional.of(skill);
    }
}
