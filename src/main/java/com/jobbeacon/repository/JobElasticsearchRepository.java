package com.jobbeacon.repository;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.Operator;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.StringTermsBucket;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.JsonData;
import com.jobbeacon.address.AdminUnitCoordinates;
import com.jobbeacon.dto.request.JobSearchRequest;
import com.jobbeacon.dto.response.JobMapResponse;
import com.jobbeacon.dto.response.JobSummaryResponse;
import com.jobbeacon.dto.response.PageResponse;
import com.jobbeacon.exception.base.BadRequestException;
import com.jobbeacon.exception.base.InternalServerError;
import com.jobbeacon.search.ElasticsearchProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Repository;

import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Repository
@RequiredArgsConstructor
public class JobElasticsearchRepository {

    private final ElasticsearchClient elasticsearchClient;
    private final ElasticsearchProperties properties;

    /** index.max_result_window set by Jobbeacon-sync (JobsIndex): from + size must not exceed it. */
    static final int MAX_RESULT_WINDOW = 100_000;

    public PageResponse<JobSummaryResponse> search(JobSearchRequest request) {
        int page = Math.max(request.getPage() - 1, 0);
        int requestedSize = request.getSize() > 0 ? request.getSize() : 10;
        long requestedFrom = (long) page * requestedSize;
        // Past the window Elasticsearch rejects the query: ask only for hits inside it
        // (size 0 still returns the total), so deep pages come back empty instead of 500.
        int from = (int) Math.min(requestedFrom, MAX_RESULT_WINDOW);
        int size = (int) Math.max(Math.min(requestedSize, MAX_RESULT_WINDOW - requestedFrom), 0);
        String keyword = text(request.getKeyword());
        String sortBy = sortField(request.getSortBy(), keyword);

        try {
            SearchResponse<JsonData> response = elasticsearchClient.search(search -> {
                search.index(properties.getIndex())
                        .from(from)
                        .size(size)
                        .trackTotalHits(total -> total.enabled(true))
                        .query(query -> query.bool(bool -> applyFilters(bool, request, keyword)));
                if ("max_salary".equals(sortBy)) {
                    search.sort(sort -> sort.field(field -> field.field("max_salary").order(SortOrder.Desc)));
                } else if (!"relevance".equals(sortBy)) {
                    search.sort(sort -> sort.field(field -> field.field("posted_date").order(SortOrder.Desc)));
                }
                return search;
            }, JsonData.class);
            List<JobSummaryResponse> content = new ArrayList<>();
            for (Hit<JsonData> hit : response.hits().hits()) {
                if (hit.source() == null) {
                    continue;
                }
                content.add(toSummary(hit.id(), hit.source().to(Map.class)));
            }
            long total = response.hits().total() == null ? content.size() : response.hits().total().value();
            return PageResponse.of(content, (int) Math.min(total, Integer.MAX_VALUE));
        } catch (IOException | ElasticsearchException exception) {
            log.error("Job search failed because Elasticsearch is unavailable", exception);
            throw new InternalServerError("search_unavailable", "search_unavailable", null);
        }
    }

    /** More pins than there are wards (3 321) and provinces (34), so no pin is ever cut off. */
    static final int MAX_PINS = 4_000;

    /**
     * Pins for every job the same request would list: one per ward (or province when that is all a posting
     * names), counted in jobs. With {@code bbox}, only jobs and pins inside the box.
     */
    public JobMapResponse map(JobSearchRequest request) {
        String keyword = text(request.getKeyword());
        Box box = Box.parse(request.getBbox());
        try {
            SearchResponse<JsonData> response = elasticsearchClient.search(search -> search
                    .index(properties.getIndex())
                    .size(0)
                    .query(query -> query.bool(bool -> applyFilters(bool, request, keyword)))
                    .aggregations("places", places -> places
                            .nested(nested -> nested.path("places"))
                            .aggregations("in_view", inView -> inView
                                    .filter(box == null ? Query.of(all -> all.matchAll(match -> match)) : box.query())
                                    .aggregations("jobs", jobs -> jobs.reverseNested(reverse -> reverse))
                                    .aggregations("pins", pins -> pins
                                            .terms(terms -> terms.field("places.key").size(MAX_PINS))
                                            .aggregations("jobs", jobs -> jobs.reverseNested(reverse -> reverse)))))
                    .aggregations("without_location", without -> without
                            .filter(filter -> filter.bool(bool -> bool.mustNot(not -> not.nested(nested -> nested
                                    .path("places")
                                    .query(inner -> inner.exists(exists -> exists.field("places.key")))))))),
                    JsonData.class);
            Aggregate inView = response.aggregations().get("places").nested().aggregations().get("in_view");
            List<JobMapResponse.Point> points = new ArrayList<>();
            for (StringTermsBucket bucket : inView.filter().aggregations().get("pins").sterms().buckets().array()) {
                JobMapResponse.Point point = point(bucket.key().stringValue(),
                        bucket.aggregations().get("jobs").reverseNested().docCount());
                if (point != null) {
                    points.add(point);
                }
            }
            return new JobMapResponse(
                    points,
                    inView.filter().aggregations().get("jobs").reverseNested().docCount(),
                    response.aggregations().get("without_location").filter().docCount()
            );
        } catch (IOException | ElasticsearchException exception) {
            log.error("Job map failed because Elasticsearch is unavailable", exception);
            throw new InternalServerError("search_unavailable", "search_unavailable", null);
        }
    }

    private static JobMapResponse.Point point(String key, long jobCount) {
        if (key.startsWith("w:")) {
            AdminUnitCoordinates.Point ward = AdminUnitCoordinates.ward(key.substring(2));
            return ward == null ? null : new JobMapResponse.Point(
                    key, ward.lat(), ward.lon(), "ward", ward.name() + ", " + ward.provinceName(), jobCount);
        }
        if (key.startsWith("p:")) {
            AdminUnitCoordinates.Point province = AdminUnitCoordinates.province(key.substring(2));
            return province == null ? null : new JobMapResponse.Point(
                    key, province.lat(), province.lon(), "province", province.name(), jobCount);
        }
        return null;
    }

    /** The map's visible area, as Leaflet's toBBoxString writes it: minLon,minLat,maxLon,maxLat. */
    record Box(double minLon, double minLat, double maxLon, double maxLat) {

        static Box parse(String value) {
            if (value == null || value.isBlank()) {
                return null;
            }
            String[] parts = value.split(",");
            if (parts.length != 4) {
                throw new BadRequestException("invalid_bbox");
            }
            try {
                Box box = new Box(Double.parseDouble(parts[0].trim()), Double.parseDouble(parts[1].trim()),
                        Double.parseDouble(parts[2].trim()), Double.parseDouble(parts[3].trim()));
                if (box.minLat < -90 || box.maxLat > 90 || box.minLat > box.maxLat
                        || box.minLon < -180 || box.maxLon > 180 || box.minLon > box.maxLon) {
                    throw new BadRequestException("invalid_bbox");
                }
                return box;
            } catch (NumberFormatException exception) {
                throw new BadRequestException("invalid_bbox");
            }
        }

        /** Matches a place document (inside the {@code places} nested context). */
        Query query() {
            return Query.of(query -> query.geoBoundingBox(geo -> geo
                    .field("places.location")
                    .boundingBox(bounds -> bounds.tlbr(corners -> corners
                            .topLeft(corner -> corner.latlon(point -> point.lat(maxLat).lon(minLon)))
                            .bottomRight(corner -> corner.latlon(point -> point.lat(minLat).lon(maxLon)))))));
        }
    }

    /** Titles to search for; a job counts when it has every word of one of them. */
    public record TitleQuery(String title, float boost) {
    }

    public record TitleHit(UUID jobId, String title) {
    }

    /** Jobs that have not expired, best title first, then newest. */
    public List<TitleHit> findOpenByTitles(List<TitleQuery> titles, int size) {
        try {
            SearchResponse<JsonData> response = elasticsearchClient.search(search -> search
                    .index(properties.getIndex())
                    .size(size)
                    .source(source -> source.filter(filter -> filter.includes("title")))
                    .query(query -> query.bool(bool -> {
                        bool.minimumShouldMatch("1");
                        for (TitleQuery title : titles) {
                            bool.should(should -> should.constantScore(constant -> constant
                                    .boost(title.boost())
                                    .filter(filter -> filter.match(match -> match
                                            .field("title").query(title.title()).operator(Operator.And)))));
                        }
                        return bool.filter(filter -> filter.bool(open -> open
                                .minimumShouldMatch("1")
                                .should(should -> should.bool(none -> none
                                        .mustNot(not -> not.exists(exists -> exists.field("expired_date")))))
                                .should(should -> should.range(range -> range
                                        .date(date -> date.field("expired_date").gt("now"))))));
                    }))
                    .sort(sort -> sort.score(score -> score.order(SortOrder.Desc)))
                    .sort(sort -> sort.field(field -> field.field("posted_date").order(SortOrder.Desc))), JsonData.class);
            List<TitleHit> hits = new ArrayList<>();
            for (Hit<JsonData> hit : response.hits().hits()) {
                if (hit.source() != null) {
                    hits.add(new TitleHit(UUID.fromString(hit.id()), text(hit.source().to(Map.class).get("title"))));
                }
            }
            return hits;
        } catch (IOException | ElasticsearchException exception) {
            throw new InternalServerError("search_unavailable", "search_unavailable", null);
        }
    }

    private JobSummaryResponse toSummary(String hitId, Map<String, Object> source) {
        Object id = source.get("id");
        List<String> locations = source.get("locations") instanceof List<?> values
                ? values.stream().map(String::valueOf).toList()
                : List.of();
        List<String> placeKeys = source.get("places") instanceof List<?> places
                ? places.stream()
                .filter(Map.class::isInstance)
                .map(place -> ((Map<?, ?>) place).get("key"))
                .filter(Objects::nonNull)
                .map(String::valueOf)
                .toList()
                : List.of();
        return new JobSummaryResponse(
                id == null ? UUID.fromString(hitId) : UUID.fromString(String.valueOf(id)),
                text(source.get("title")),
                text(source.get("company_name")),
                longValue(source.get("min_salary")),
                longValue(source.get("max_salary")),
                locations,
                text(source.get("currency")),
                text(source.get("company_logo_url")),
                instant(source.get("posted_date")),
                placeKeys
        );
    }

    private BoolQuery.Builder applyFilters(BoolQuery.Builder bool, JobSearchRequest request, String keyword) {
        if (keyword.isEmpty()) {
            bool.must(must -> must.matchAll(match -> match));
        } else {
            bool.must(must -> must.multiMatch(match -> {
                var builder = match.query(keyword)
                        .fields("title^3", "company_name^2", "skills.name^2", "description", "locations");
                // "kế toán" must stay together. Separate tokens match "thiết kế" plus "toàn thời gian".
                if (keyword.indexOf(' ') >= 0) {
                    builder.type(TextQueryType.Phrase);
                } else {
                    builder.operator(Operator.And);
                }
                return builder;
            }));
        }

        List<String> places = new ArrayList<>(split(request.getLocations()));
        places.addAll(split(request.getLocation(), "\\|"));
        filterLocations(bool, distinct(places));
        filterFieldMatches(bool, "categories.name", split(request.getCategories()));
        filterFieldMatches(bool, "skills.name", split(request.getSkills()));
        filterTerms(bool, "employment_type", split(request.getEmploymentTypes()));
        filterTerms(bool, "sources.domain", split(request.getSources()));
        filterExperience(bool, split(request.getExperience()));
        filterPostedWithin(bool, split(request.getPostedWithin()));
        filterSalary(bool, request.getMinSalary(), request.getMaxSalary());
        filterPlace(bool, text(request.getPlace()));
        filterBox(bool, Box.parse(request.getBbox()));
        return bool;
    }

    /** Jobs with a pin at this key (w:<ward id> or p:<province id>). */
    private void filterPlace(BoolQuery.Builder bool, String key) {
        if (key.isEmpty()) {
            return;
        }
        bool.filter(filter -> filter.nested(nested -> nested
                .path("places")
                .query(query -> query.term(term -> term.field("places.key").value(key)))));
    }

    /** Jobs with at least one pin inside the box. */
    private void filterBox(BoolQuery.Builder bool, Box box) {
        if (box == null) {
            return;
        }
        bool.filter(filter -> filter.nested(nested -> nested.path("places").query(box.query())));
    }

    private void filterLocations(BoolQuery.Builder bool, List<String> places) {
        if (places.isEmpty()) {
            return;
        }
        bool.filter(filter -> filter.bool(inner -> {
            inner.minimumShouldMatch("1");
            for (String place : places) {
                inner.should(should -> should.bool(either -> {
                    either.minimumShouldMatch("1");
                    either.should(s -> s.matchPhrase(phrase -> phrase.field("locations").query(place)));
                    either.should(s -> s.matchPhrase(phrase -> phrase.field("province_names").query(place)));
                    return either;
                }));
            }
            return inner;
        }));
    }

    private void filterFieldMatches(BoolQuery.Builder bool, String field, List<String> values) {
        if (values.isEmpty()) {
            return;
        }
        bool.filter(filter -> filter.bool(inner -> {
            inner.minimumShouldMatch("1");
            for (String value : values) {
                // Phrase keeps "Kế toán" together and avoids one match query per token,
                // which overflows Elasticsearch when a parent category expands to many names.
                inner.should(should -> should.matchPhrase(phrase -> phrase.field(field).query(value)));
            }
            return inner;
        }));
    }

    private void filterTerms(BoolQuery.Builder bool, String field, List<String> values) {
        if (values.isEmpty()) {
            return;
        }
        bool.filter(filter -> filter.bool(inner -> {
            inner.minimumShouldMatch("1");
            for (String value : values) {
                inner.should(should -> should.term(term -> term.field(field).value(value)));
            }
            return inner;
        }));
    }

    private void filterExperience(BoolQuery.Builder bool, List<String> values) {
        List<String> known = values.stream()
                .filter(value -> value.equals("none") || value.equals("y1_3") || value.equals("y3_5") || value.equals("y5"))
                .toList();
        if (known.isEmpty()) {
            return;
        }
        bool.filter(filter -> filter.bool(inner -> {
            inner.minimumShouldMatch("1");
            for (String value : known) {
                switch (value) {
                    case "none" -> inner.should(should -> should.range(range -> range
                            .number(number -> number.field("experience_months").lte(0.0))));
                    case "y1_3" -> inner.should(should -> should.range(range -> range
                            .number(number -> number.field("experience_months").gte(12.0).lte(36.0))));
                    case "y3_5" -> inner.should(should -> should.range(range -> range
                            .number(number -> number.field("experience_months").gte(36.0).lte(60.0))));
                    case "y5" -> inner.should(should -> should.range(range -> range
                            .number(number -> number.field("experience_months").gte(60.0))));
                    default -> {
                    }
                }
            }
            return inner;
        }));
    }

    private void filterPostedWithin(BoolQuery.Builder bool, List<String> values) {
        String since = null;
        if (values.contains("30d")) {
            since = "now-30d";
        } else if (values.contains("7d")) {
            since = "now-7d";
        } else if (values.contains("24h")) {
            since = "now-24h";
        }
        if (since == null) {
            return;
        }
        String postedSince = since;
        bool.filter(filter -> filter.range(range -> range.date(date -> date.field("posted_date").gte(postedSince))));
    }

    private void filterSalary(BoolQuery.Builder bool, Long minSalary, Long maxSalary) {
        if (minSalary != null) {
            double min = minSalary.doubleValue();
            bool.filter(filter -> filter.bool(inner -> inner
                    .minimumShouldMatch("1")
                    .should(should -> should.range(range -> range.number(number -> number.field("max_salary").gte(min))))
                    .should(should -> should.range(range -> range.number(number -> number.field("min_salary").gte(min))))));
        }
        if (maxSalary != null) {
            double max = maxSalary.doubleValue();
            bool.filter(filter -> filter.bool(inner -> inner
                    .minimumShouldMatch("1")
                    .should(should -> should.range(range -> range.number(number -> number.field("min_salary").lte(max))))
                    .should(should -> should.range(range -> range.number(number -> number.field("max_salary").lte(max))))));
        }
    }

    private String sortField(String sortBy, String keyword) {
        if (sortBy == null || sortBy.isBlank() || "posted_date".equals(sortBy)) {
            return "posted_date";
        }
        if ("relevance".equals(sortBy)) {
            return keyword.isEmpty() ? "posted_date" : "relevance";
        }
        if ("max_salary".equals(sortBy)) {
            return "max_salary";
        }
        return "posted_date";
    }

    private List<String> split(String value) {
        return split(value, ",");
    }

    private List<String> split(String value, String separator) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(separator))
                .map(String::trim)
                .filter(item -> !item.isEmpty())
                .toList();
    }

    private List<String> distinct(List<String> values) {
        Set<String> unique = new LinkedHashSet<>();
        for (String value : values) {
            if (!value.isBlank()) {
                unique.add(value);
            }
        }
        return List.copyOf(unique);
    }

    private String text(String value) {
        return value == null ? "" : value.trim();
    }

    private String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return null;
        }
        return Long.valueOf(String.valueOf(value));
    }

    private Instant instant(Object value) {
        if (value == null) {
            return null;
        }
        return Instant.parse(String.valueOf(value));
    }
}
