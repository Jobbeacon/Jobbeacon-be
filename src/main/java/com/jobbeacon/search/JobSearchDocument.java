package com.jobbeacon.search;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record JobSearchDocument(
        UUID id,
        String title,
        String titleKey,
        String description,
        String benefits,
        UUID companyId,
        String companyName,
        String companyLogoUrl,
        List<Ref> skills,
        List<Ref> categories,
        List<String> locations,
        List<String> provinceIds,
        List<String> provinceNames,
        String employmentType,
        Integer experienceMonths,
        Long minSalary,
        Long maxSalary,
        String currency,
        String salaryPeriod,
        Instant postedDate,
        Instant expiredDate,
        List<SourceRef> sources,
        List<Place> places
) {
    public record Ref(UUID id, String name) {
    }

    public record SourceRef(String domain, String jobUrl) {
    }

    /**
     * Where a job sits on the map. {@code key} is {@code w:<ward id>} or {@code p:<province id>} when the job
     * names only a province; {@code location} is that unit's centre, so it is approximate by design.
     */
    public record Place(
            String key,
            String wardId,
            String wardName,
            String provinceId,
            String provinceName,
            GeoPoint location,
            String precision
    ) {
    }

    public record GeoPoint(double lat, double lon) {
    }
}
