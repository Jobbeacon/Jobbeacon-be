package com.jobbeacon.dto.response;

import java.util.List;

/**
 * Pins for the jobs that match the search filters.
 *
 * @param totalInView     jobs with at least one pin inside the requested box (all of Vietnam without one)
 * @param withoutLocation matching jobs that have no pin at all (remote, or a place that could not be mapped)
 */
public record JobMapResponse(List<Point> points, long totalInView, long withoutLocation) {

    /**
     * @param key       w:<ward id> or p:<province id>; pass it back as {@code place} to list the jobs of a pin
     * @param precision ward, or province when the postings name only the province
     * @param jobCount  jobs at this pin, a job with two offices in one ward counted once
     */
    public record Point(String key, double lat, double lon, String precision, String label, long jobCount) {
    }
}
