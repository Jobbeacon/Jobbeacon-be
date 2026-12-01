package com.jobbeacon.dto.response;

/**
 * Job title autocomplete item: the most common original title among jobs sharing one normalized title key, and how
 * many jobs share it.
 */
public record TitleSuggestion(String text, long count) {
}
