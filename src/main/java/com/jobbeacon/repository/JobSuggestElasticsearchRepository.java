package com.jobbeacon.repository;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregation;
import co.elastic.clients.elasticsearch._types.aggregations.StringTermsBucket;
import co.elastic.clients.elasticsearch._types.query_dsl.Intervals;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.util.NamedValue;
import com.jobbeacon.dto.response.CompanySuggestion;
import com.jobbeacon.dto.response.TitleSuggestion;
import com.jobbeacon.search.ElasticsearchProperties;
import com.jobbeacon.search.KeywordPhraseExtractor;
import com.jobbeacon.utils.dedup.TextNormalizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Search-as-you-type suggestions straight from the {@code jobs} index: keyword phrases cut from matching job titles
 * (see {@link KeywordPhraseExtractor}) and companies grouped by {@code company_id}. Typed words must appear next to each other and in the typed order, the last
 * one as a prefix, accents ignored. Company groups come best match first, then by job count. Errors never propagate; the
 * caller just gets an empty list.
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class JobSuggestElasticsearchRepository {

    private static final String TEXT_ANALYZER = "vi_text";
    private static final String GROUPS = "groups";
    private static final String TOP = "top";
    private static final String BEST_SCORE = "best_score";
    private static final int TITLE_HITS = 200;

    private final ElasticsearchClient elasticsearchClient;
    private final ElasticsearchProperties properties;

    /**
     * Keyword phrases from titles matching {@code q} as typed. When nothing matches, retries allowing a typo in every
     * word, and phrases then follow the corrected spelling.
     */
    public List<TitleSuggestion> suggestTitles(String q, int size) {
        List<String> words = words(q);
        if (words.isEmpty() || size <= 0) {
            return List.of();
        }
        try {
            List<TitleSuggestion> titles = titles(phrasePrefix("title.suggest", words), q, false, size);
            if (!titles.isEmpty()) {
                return titles;
            }
            try {
                return titles(fuzzyPhrase("title", words, true), q, true, size);
            } catch (IOException | ElasticsearchException exception) {
                // An interval prefix fails once it expands to more than 128 indexed words; retry with typos only.
                log.info("(suggestTitles) fuzzy prefix failed for q={}, retrying without prefix: {}", q,
                        exception.getMessage());
                return titles(fuzzyPhrase("title", words, false), q, true, size);
            }
        } catch (IOException | ElasticsearchException | IllegalStateException exception) {
            log.warn("(suggestTitles) Elasticsearch failed for q={}: {}", q, exception.getMessage());
            return List.of();
        }
    }

    /** Companies whose name matches {@code q} as typed, with their job count and logo. */
    public List<CompanySuggestion> suggestCompanies(String q, int size) {
        List<String> words = words(q);
        if (words.isEmpty() || size <= 0) {
            return List.of();
        }
        try {
            SearchResponse<Void> response = search(phrasePrefix("company_name.suggest", words),
                    groups("company_id", size, Aggregation.of(top -> top.topHits(hits -> hits
                            .size(1)
                            .source(source -> source.filter(filter -> filter
                                    .includes("company_name", "company_logo_url")))))));
            List<CompanySuggestion> companies = new ArrayList<>();
            for (StringTermsBucket bucket : buckets(response)) {
                CompanySuggestion company = company(bucket);
                if (company != null) {
                    companies.add(company);
                }
            }
            return companies;
        } catch (IOException | ElasticsearchException | IllegalStateException exception) {
            log.warn("(suggestCompanies) Elasticsearch failed for q={}: {}", q, exception.getMessage());
            return List.of();
        }
    }

    /** Keyword phrases (not whole titles) from up to {@value #TITLE_HITS} best-matching titles. */
    private List<TitleSuggestion> titles(Query query, String q, boolean fuzzy, int size) throws IOException {
        SearchResponse<Map> response = elasticsearchClient.search(search -> search
                .index(properties.getIndex())
                .size(TITLE_HITS)
                .source(source -> source.filter(filter -> filter.includes("title")))
                .query(query), Map.class);
        List<String> titles = new ArrayList<>();
        for (Hit<Map> hit : response.hits().hits()) {
            String title = hit.source() == null ? null : string(hit.source().get("title"));
            if (title != null) {
                titles.add(title);
            }
        }
        return KeywordPhraseExtractor.extract(titles, q, fuzzy, size);
    }

    private SearchResponse<Void> search(Query query, Aggregation groups) throws IOException {
        return elasticsearchClient.search(search -> search
                .index(properties.getIndex())
                .size(0)
                .query(query)
                .aggregations(GROUPS, groups), Void.class);
    }

    /** Terms buckets ordered by their best-matching job, then by job count, each with the given sub-aggregation. */
    private static Aggregation groups(String field, int size, Aggregation top) {
        return Aggregation.of(a -> a
                .terms(terms -> terms
                        .field(field)
                        .size(size)
                        .order(List.of(NamedValue.of(BEST_SCORE, SortOrder.Desc), NamedValue.of("_count", SortOrder.Desc))))
                .aggregations(BEST_SCORE, Aggregation.of(max -> max.max(m -> m.script(script -> script.source("_score")))))
                .aggregations(TOP, top));
    }

    /**
     * The words next to each other in the typed order, the last one as a prefix ("kế to" matches "Kế toán", "toán tổng"
     * matches "Kế toán tổng hợp", but "ke toan" does not match "Thiết kế ... toàn quốc"). On a search_as_you_type field
     * the last word is looked up in its prefix sub-field, so short prefixes never expand into many terms.
     */
    private static Query phrasePrefix(String field, List<String> words) {
        return Query.of(query -> query.matchPhrasePrefix(match -> match.field(field).query(String.join(" ", words))));
    }

    /**
     * Like {@link #phrasePrefix} but every word may have a typo; with {@code prefix} the last word may also be
     * incomplete. Search_as_you_type fields do not support intervals, so this runs on the plain text field.
     */
    private static Query fuzzyPhrase(String field, List<String> words, boolean prefix) {
        List<Intervals> rules = new ArrayList<>();
        int last = words.size() - 1;
        for (int i = 0; i < last; i++) {
            rules.add(fuzzyRule(words.get(i)));
        }
        Intervals lastWord = fuzzyRule(words.get(last));
        rules.add(prefix
                ? Intervals.of(rule -> rule.anyOf(anyOf -> anyOf.intervals(lastWord,
                        Intervals.of(p -> p.prefix(start -> start.prefix(words.get(last)))))))
                : lastWord);
        return Query.of(query -> query.intervals(intervals -> intervals
                .field(field)
                .allOf(allOf -> allOf.intervals(rules).ordered(true).maxGaps(0))));
    }

    private static Intervals fuzzyRule(String word) {
        return Intervals.of(rule -> rule.fuzzy(fuzzy -> fuzzy
                .term(word)
                // Fuzzy rules do not analyze their term; normalize it like the indexed text.
                .analyzer(TEXT_ANALYZER)
                .fuzziness("AUTO")
                .prefixLength(1)));
    }

    /** Words folded like {@code vi_text} (no accents, lowercase, punctuation as separators). */
    private static List<String> words(String q) {
        String folded = TextNormalizer.fold(q);
        if (folded.isEmpty()) {
            return List.of();
        }
        return Arrays.stream(folded.split("\\s+")).filter(word -> !word.isEmpty()).toList();
    }

    private static List<StringTermsBucket> buckets(SearchResponse<Void> response) {
        Aggregate groups = response.aggregations().get(GROUPS);
        if (groups == null || !groups.isSterms()) {
            return List.of();
        }
        return groups.sterms().buckets().array();
    }

    private static CompanySuggestion company(StringTermsBucket bucket) {
        UUID id;
        try {
            id = UUID.fromString(bucket.key().stringValue());
        } catch (IllegalArgumentException exception) {
            return null;
        }
        List<Hit<JsonData>> hits = bucket.aggregations().get(TOP).topHits().hits().hits();
        if (hits.isEmpty() || hits.get(0).source() == null) {
            return null;
        }
        Map<?, ?> source = hits.get(0).source().to(Map.class);
        String name = string(source.get("company_name"));
        if (name == null) {
            return null;
        }
        return new CompanySuggestion(id, name, string(source.get("company_logo_url")), bucket.docCount());
    }

    private static String string(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }
}
