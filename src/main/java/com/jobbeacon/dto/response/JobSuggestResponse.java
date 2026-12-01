package com.jobbeacon.dto.response;

import java.util.List;

/**
 * Autocomplete suggestions for the job search box, grouped into titles, skills and companies.
 */
public record JobSuggestResponse(List<TitleSuggestion> titles, List<SkillSuggestion> skills,
                                 List<CompanySuggestion> companies) {

    public static JobSuggestResponse empty() {
        return new JobSuggestResponse(List.of(), List.of(), List.of());
    }
}
