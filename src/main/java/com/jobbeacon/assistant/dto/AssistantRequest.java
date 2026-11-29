package com.jobbeacon.assistant.dto;

/**
 * @param language "vi" (default) or "en": the language of the answer
 * @param refresh  generate a new answer instead of reusing the cached one
 */
public record AssistantRequest(String language, Boolean refresh) {

    public static final AssistantRequest DEFAULT = new AssistantRequest(null, null);

    public String resolvedLanguage() {
        return "en".equalsIgnoreCase(language) ? "en" : "vi";
    }

    public boolean shouldRefresh() {
        return Boolean.TRUE.equals(refresh);
    }
}
