package com.jobbeacon.dto.response;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record JobSummaryResponse(
        UUID id,
        String title,
        String companyName,
        Long minSalary,
        Long maxSalary,
        List<String> location,
        String currency,
        String companyLogoUrl,
        Instant postedDate,
        /** Ghim trên bản đồ của job (w:<mã phường> hoặc p:<mã tỉnh>). */
        List<String> placeKeys
) {
    /** For JPQL constructor expressions (JobRepository), which read Postgres and have no map pins. */
    public JobSummaryResponse(UUID id, String title, String companyName, Long minSalary, Long maxSalary,
                              List<String> location, String currency, String companyLogoUrl, Instant postedDate) {
        this(id, title, companyName, minSalary, maxSalary, location, currency, companyLogoUrl, postedDate, List.of());
    }
}