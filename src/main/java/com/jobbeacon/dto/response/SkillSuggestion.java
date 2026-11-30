package com.jobbeacon.dto.response;

import java.util.UUID;

/**
 * Skill autocomplete item: the skill's id and display name plus the number of jobs mapped to it.
 */
public record SkillSuggestion(UUID id, String name, long count) {
}
