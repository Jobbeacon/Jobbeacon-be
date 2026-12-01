package com.jobbeacon.service;

import com.jobbeacon.dto.response.JobSuggestResponse;

public interface JobSuggestService {

    /**
     * Autocomplete for the job search box: matching titles, skills and companies. {@code q} is trimmed and cut to 50
     * characters; shorter than 2 characters once accents are removed yields three empty lists. {@code size} defaults
     * to 5 and is clamped to 1..10. Answers are cached in Redis for a short time, keyed by the accent-free query, so
     * {@code "kế toán"} and {@code "ke toan"} share an entry. A failing source (Elasticsearch, database) leaves its
     * group empty; Redis being down only disables the cache.
     */
    JobSuggestResponse suggest(String q, Integer size);
}
