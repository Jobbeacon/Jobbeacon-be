package com.jobbeacon.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.synonyms.GetSynonymResponse;
import co.elastic.clients.elasticsearch.synonyms.SynonymRuleRead;
import com.jobbeacon.utils.dedup.TextNormalizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Job-title synonyms from the Elasticsearch synonyms set {@value #SET_ID} that Jobbeacon-sync fills (Solr rules such as
 * {@code "lap trinh vien, developer, dev"}). Terms are folded like {@code vi_text}. Rules are cached for
 * {@link #TTL}; when Elasticsearch fails the set is treated as empty for {@link #FAILURE_TTL} and nothing is thrown.
 */
@Slf4j
@Component
public class SearchSynonyms {

    public static final String SET_ID = "jobs-synonyms";
    static final Duration TTL = Duration.ofMinutes(10);
    /** After a failed load the empty set is kept only this long, so synonyms come back soon. */
    static final Duration FAILURE_TTL = Duration.ofSeconds(30);
    private static final int MAX_RULES = 10_000;
    private static final int MAX_EXPANSIONS = 8;
    /** A typed prefix must be at least this long (folded) to pick up the synonyms of a longer term. */
    private static final int MIN_PREFIX = 4;

    private final ElasticsearchClient elasticsearchClient;
    private final Clock clock;
    private volatile Map<String, Set<String>> cached;
    private volatile Instant loadedAt = Instant.EPOCH;
    private volatile Duration ttl = TTL;
    private volatile boolean fixed;

    @Autowired
    public SearchSynonyms(ElasticsearchClient elasticsearchClient) {
        this(elasticsearchClient, Clock.systemUTC());
    }

    SearchSynonyms(ElasticsearchClient elasticsearchClient, Clock clock) {
        this.elasticsearchClient = elasticsearchClient;
        this.clock = clock;
    }

    /** No synonyms at all, for callers built without Elasticsearch synonyms. */
    public static SearchSynonyms none() {
        SearchSynonyms synonyms = new SearchSynonyms(null, Clock.systemUTC());
        synonyms.cached = Map.of();
        synonyms.fixed = true;
        return synonyms;
    }

    /**
     * Synonyms of the folded query {@code q}: those of the term it equals, else of the terms it is a long enough prefix
     * of ("lap trinh v" → "developer", ...). The query itself is never returned; at most {@value #MAX_EXPANSIONS}.
     */
    public List<String> expand(String q) {
        String folded = TextNormalizer.fold(q);
        if (folded.isEmpty()) {
            return List.of();
        }
        Map<String, Set<String>> rules = rules();
        Set<String> result = new LinkedHashSet<>();
        Set<String> exact = rules.get(folded);
        if (exact != null) {
            result.addAll(exact);
        } else if (folded.length() >= MIN_PREFIX) {
            rules.entrySet().stream()
                    .filter(entry -> entry.getKey().startsWith(folded)
                            && folded.length() * 2 >= entry.getKey().length())
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> result.addAll(entry.getValue()));
        }
        result.remove(folded);
        return result.stream().limit(MAX_EXPANSIONS).toList();
    }

    /** Folded term → its synonyms (without itself). */
    Map<String, Set<String>> rules() {
        Instant now = clock.instant();
        Map<String, Set<String>> current = cached;
        if (fixed) {
            return current;
        }
        if (current != null && now.isBefore(loadedAt.plus(ttl))) {
            return current;
        }
        synchronized (this) {
            if (cached != null && now.isBefore(loadedAt.plus(ttl))) {
                return cached;
            }
            Map<String, Set<String>> loaded = load();
            ttl = loaded == null ? FAILURE_TTL : TTL;
            cached = loaded == null ? Map.of() : loaded;
            loadedAt = now;
            return cached;
        }
    }

    /** The parsed set, or {@code null} when Elasticsearch fails. */
    private Map<String, Set<String>> load() {
        try {
            GetSynonymResponse response = elasticsearchClient.synonyms()
                    .getSynonym(request -> request.id(SET_ID).size(MAX_RULES));
            List<String> rules = new ArrayList<>();
            for (SynonymRuleRead rule : response.synonymsSet()) {
                rules.add(rule.synonyms());
            }
            return parse(rules);
        } catch (Exception exception) {
            log.warn("(SearchSynonyms) cannot load synonyms set {}: {}", SET_ID, exception.getMessage());
            return null;
        }
    }

    /**
     * Solr rules to folded term → synonyms. {@code "a, b"} links every term both ways; {@code "a, b => c"} only maps
     * the left terms to the right ones.
     */
    static Map<String, Set<String>> parse(Collection<String> rules) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        for (String rule : rules) {
            if (rule == null || rule.isBlank()) {
                continue;
            }
            int arrow = rule.indexOf("=>");
            List<String> left = terms(arrow < 0 ? rule : rule.substring(0, arrow));
            List<String> right = arrow < 0 ? left : terms(rule.substring(arrow + 2));
            for (String term : left) {
                for (String synonym : right) {
                    if (!synonym.equals(term)) {
                        map.computeIfAbsent(term, key -> new LinkedHashSet<>()).add(synonym);
                    }
                }
            }
        }
        return map;
    }

    private static List<String> terms(String side) {
        List<String> terms = new ArrayList<>();
        for (String part : side.split(",")) {
            String folded = TextNormalizer.fold(part);
            if (!folded.isEmpty() && !terms.contains(folded)) {
                terms.add(folded);
            }
        }
        return terms;
    }
}
