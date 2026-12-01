package com.jobbeacon.dto.response;

/**
 * A pin for a job: the centre of its ward, or of its province when the posting names only the province.
 * Never the exact office address.
 */
public record JobPlaceResponse(
        String key,
        String wardName,
        String provinceName,
        double lat,
        double lon,
        String precision
) {
}
