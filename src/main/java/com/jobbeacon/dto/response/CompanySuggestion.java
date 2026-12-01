package com.jobbeacon.dto.response;

import java.util.UUID;

/**
 * Company autocomplete item: the company, its logo (may be null) and the number of indexed jobs it has.
 */
public record CompanySuggestion(UUID id, String name, String logoUrl, long count) {
}
