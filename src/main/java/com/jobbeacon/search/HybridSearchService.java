package com.jobbeacon.search;

import com.jobbeacon.dto.request.JobSearchRequest;
import com.jobbeacon.dto.response.JobSearchPageResponse;
import com.jobbeacon.dto.response.JobSummaryResponse;
import com.jobbeacon.repository.JobElasticsearchRepository;
import com.jobbeacon.repository.JobVectorSearchRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Job search mixing the Elasticsearch (lexical) ranking with a pgvector (semantic) one by RRF.
 * Request filters apply to both; any semantic failure falls back to the lexical result.
 */
@Slf4j
@Service
public class HybridSearchService {

    public enum Mode { LEXICAL, VECTOR, HYBRID }

    private final JobElasticsearchRepository jobElasticsearchRepository;
    private final JobVectorSearchRepository jobVectorSearchRepository;
    private final QueryEmbeddingService queryEmbeddingService;
    private final boolean enabled;
    private final int lexicalDepth;
    private final int vectorDepth;
    private final double minSimilarity;
    private final int rrfK;

    public HybridSearchService(JobElasticsearchRepository jobElasticsearchRepository,
                               JobVectorSearchRepository jobVectorSearchRepository,
                               QueryEmbeddingService queryEmbeddingService,
                               @Value("${app.search.hybrid.enabled:false}") boolean enabled,
                               @Value("${app.search.hybrid.lexical-depth:100}") int lexicalDepth,
                               @Value("${app.search.hybrid.vector-depth:100}") int vectorDepth,
                               @Value("${app.search.hybrid.min-similarity:0.6}") double minSimilarity,
                               @Value("${app.search.hybrid.rrf-k:60}") int rrfK) {
        this.jobElasticsearchRepository = jobElasticsearchRepository;
        this.jobVectorSearchRepository = jobVectorSearchRepository;
        this.queryEmbeddingService = queryEmbeddingService;
        this.enabled = enabled;
        this.lexicalDepth = lexicalDepth;
        this.vectorDepth = vectorDepth;
        this.minSimilarity = minSimilarity;
        this.rrfK = rrfK;
    }

    /** Hybrid when enabled and applicable (keyword, relevance sort, not exact); otherwise the lexical search. */
    public JobSearchPageResponse search(JobSearchRequest request) {
        return searchHybrid(request, applies(request) ? Mode.HYBRID : Mode.LEXICAL);
    }

    boolean applies(JobSearchRequest request) {
        String sortBy = request.getSortBy();
        return enabled
                && request.getKeyword() != null && !request.getKeyword().isBlank()
                && (sortBy == null || sortBy.isBlank() || "relevance".equals(sortBy))
                && !Boolean.TRUE.equals(request.getExact());
    }

    /** One branch or the fusion, regardless of the enabled flag (evaluation hook). */
    public JobSearchPageResponse searchHybrid(JobSearchRequest request, Mode mode) {
        if (mode == Mode.LEXICAL || request.getKeyword() == null || request.getKeyword().isBlank()) {
            return jobElasticsearchRepository.search(request);
        }
        if (mode == Mode.VECTOR) {
            List<JobSummaryResponse> semantic = semantic(request).orElse(List.of());
            return JobSearchPageResponse.exact(page(semantic, request), semantic.size());
        }

        JobSearchPageResponse lexical = lexicalTop(request);
        Optional<List<JobSummaryResponse>> semanticResult;
        try {
            semanticResult = semantic(request);
        } catch (RuntimeException exception) {
            log.warn("(searchHybrid) semantic branch failed, lexical only: {}", exception.getMessage());
            semanticResult = Optional.empty();
        }
        if (semanticResult.isEmpty()) {
            // The caller's own page, as if hybrid were off (pages past lexical-depth included).
            return withinTop(lexical, request) ? pageOf(lexical, request) : jobElasticsearchRepository.search(request);
        }
        return fuse(lexical, semanticResult.get(), request);
    }

    JobSearchPageResponse fuse(JobSearchPageResponse lexical, List<JobSummaryResponse> semantic, JobSearchRequest request) {
        List<JobSummaryResponse> lexicalContent = lexical.getContent() == null ? List.of() : lexical.getContent();
        Map<UUID, JobSummaryResponse> byId = new LinkedHashMap<>();
        lexicalContent.forEach(job -> byId.putIfAbsent(job.id(), job));
        int semanticOnly = 0;
        for (JobSummaryResponse job : semantic) {
            if (byId.putIfAbsent(job.id(), job) == null) {
                semanticOnly++;
            }
        }
        List<UUID> fusedIds = RrfFusion.fuse(List.of(
                lexicalContent.stream().map(JobSummaryResponse::id).toList(),
                semantic.stream().map(JobSummaryResponse::id).toList()), rrfK);
        List<JobSummaryResponse> fused = new ArrayList<>(fusedIds.size());
        fusedIds.forEach(id -> fused.add(byId.get(id)));

        int lexicalTotal = lexical.getAmount();
        int total = lexicalTotal <= lexicalDepth ? fused.size() : lexicalTotal + semanticOnly;
        boolean keepFuzzy = lexical.isFuzzy() && semantic.isEmpty();
        return new JobSearchPageResponse(fusedPage(fused, lexicalTotal, request), total, keepFuzzy,
                keepFuzzy ? lexical.getDidYouMean() : null);
    }

    /**
     * The fused list is a re-ranked head; past it the page continues with the lexical results after
     * lexical-depth, skipping jobs already in the head.
     */
    private List<JobSummaryResponse> fusedPage(List<JobSummaryResponse> fused, int lexicalTotal, JobSearchRequest request) {
        int size = request.getSize() > 0 ? request.getSize() : 10;
        long from = (long) Math.max(request.getPage() - 1, 0) * size;
        List<JobSummaryResponse> content = new ArrayList<>(page(fused, request));
        if (from + size <= fused.size() || lexicalTotal <= lexicalDepth) {
            return content;
        }
        Set<UUID> inHead = new HashSet<>();
        fused.forEach(job -> inHead.add(job.id()));
        long tailFrom = lexicalDepth + Math.max(from - fused.size(), 0);
        int needed = size - content.size();
        // Over-fetch by the head size: jobs already shown in the head are skipped.
        JobSearchPageResponse tail = jobElasticsearchRepository.searchRange(request, tailFrom, needed + inHead.size());
        if (tail.getContent() != null) {
            for (JobSummaryResponse job : tail.getContent()) {
                if (content.size() >= size) {
                    break;
                }
                if (!inHead.contains(job.id())) {
                    content.add(job);
                }
            }
        }
        return content;
    }

    /** Lexical page 1 with lexical-depth hits; the caller's page/size are restored afterwards. */
    private JobSearchPageResponse lexicalTop(JobSearchRequest request) {
        int page = request.getPage();
        int size = request.getSize();
        try {
            request.setPage(1);
            request.setSize(lexicalDepth);
            return jobElasticsearchRepository.search(request);
        } finally {
            request.setPage(page);
            request.setSize(size);
        }
    }

    /** Semantic candidates passing the request filters, closest first; empty Optional when the keyword could not be embedded. */
    private Optional<List<JobSummaryResponse>> semantic(JobSearchRequest request) {
        Optional<float[]> vector = queryEmbeddingService.embed(request.getKeyword());
        if (vector.isEmpty()) {
            return Optional.empty();
        }
        List<UUID> ids = jobVectorSearchRepository
                .nearest(vector.get(), queryEmbeddingService.model(), vectorDepth, minSimilarity)
                .stream().map(JobVectorSearchRepository.VectorHit::jobId).toList();
        if (ids.isEmpty()) {
            return Optional.of(List.of());
        }
        return Optional.of(jobElasticsearchRepository.findByIdsWithFilters(request, ids));
    }

    private boolean withinTop(JobSearchPageResponse lexical, JobSearchRequest request) {
        int size = request.getSize() > 0 ? request.getSize() : 10;
        long end = (long) Math.max(request.getPage(), 1) * size;
        return lexical.getAmount() <= lexicalDepth || end <= lexicalDepth;
    }

    private JobSearchPageResponse pageOf(JobSearchPageResponse lexical, JobSearchRequest request) {
        List<JobSummaryResponse> content = lexical.getContent() == null ? List.of() : lexical.getContent();
        return new JobSearchPageResponse(page(content, request), lexical.getAmount(), lexical.isFuzzy(), lexical.getDidYouMean());
    }

    private static List<JobSummaryResponse> page(List<JobSummaryResponse> all, JobSearchRequest request) {
        int size = request.getSize() > 0 ? request.getSize() : 10;
        long from = (long) Math.max(request.getPage() - 1, 0) * size;
        if (from >= all.size()) {
            return List.of();
        }
        return List.copyOf(all.subList((int) from, (int) Math.min(from + size, all.size())));
    }
}
