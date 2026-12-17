package com.jobbeacon.search;

import com.jobbeacon.dto.request.JobSearchRequest;
import com.jobbeacon.dto.response.JobSearchPageResponse;
import com.jobbeacon.dto.response.JobSummaryResponse;
import com.jobbeacon.repository.JobElasticsearchRepository;
import com.jobbeacon.repository.JobVectorSearchRepository;
import com.jobbeacon.repository.JobVectorSearchRepository.VectorHit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HybridSearchServiceTest {

    private JobElasticsearchRepository es;
    private JobVectorSearchRepository vectors;
    private QueryEmbeddingService embeddings;
    private HybridSearchService service;

    @BeforeEach
    void setUp() {
        es = mock(JobElasticsearchRepository.class);
        vectors = mock(JobVectorSearchRepository.class);
        embeddings = mock(QueryEmbeddingService.class);
        when(embeddings.model()).thenReturn("m");
        service = new HybridSearchService(es, vectors, embeddings, true, 100, 100, 0.6, 60);
    }

    private static JobSummaryResponse job(UUID id) {
        return new JobSummaryResponse(id, "t", "c", null, null, List.of(), null, null, null, List.of());
    }

    private static List<JobSummaryResponse> jobs(int n) {
        List<JobSummaryResponse> list = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            list.add(job(UUID.randomUUID()));
        }
        return list;
    }

    private static JobSearchRequest request(String keyword) {
        JobSearchRequest request = new JobSearchRequest();
        request.setKeyword(keyword);
        request.setPage(1);
        request.setSize(10);
        request.setSortBy("relevance");
        return request;
    }

    /** Lexical top-N read by hybrid search (searchRange from 0) and the plain lexical search. */
    private void lexicalReturns(JobSearchPageResponse response) {
        when(es.search(any())).thenReturn(response);
        when(es.searchRange(any(), eq(0L), anyInt())).thenReturn(response);
    }

    private void semanticReturns(List<JobSummaryResponse> semantic) {
        when(embeddings.embed(anyString())).thenReturn(Optional.of(new float[]{1f}));
        when(vectors.nearest(any(), eq("m"), anyInt(), anyDouble()))
                .thenReturn(semantic.stream().map(j -> new VectorHit(j.id(), 0.9)).toList());
        when(es.findByIdsWithFilters(any(), any())).thenReturn(semantic);
    }

    @Test
    void fusesAndCountsUnionWhenLexicalFitsDepth() {
        List<JobSummaryResponse> lexical = jobs(3);
        List<JobSummaryResponse> semantic = List.of(lexical.get(2), job(UUID.randomUUID()));
        lexicalReturns(JobSearchPageResponse.exact(lexical, 3));
        semanticReturns(semantic);

        JobSearchRequest request = request("java");
        JobSearchPageResponse result = service.search(request);

        assertThat(result.getAmount()).isEqualTo(4);
        assertThat(result.getContent().get(0).id()).isEqualTo(lexical.get(2).id());
        assertThat(result.isFuzzy()).isFalse();
        assertThat(request.getSize()).isEqualTo(10);
    }

    @Test
    void totalAddsSemanticOnlyWhenLexicalExceedsDepth() {
        List<JobSummaryResponse> lexical = jobs(100);
        lexicalReturns(JobSearchPageResponse.exact(lexical, 500));
        semanticReturns(List.of(lexical.get(0), job(UUID.randomUUID()), job(UUID.randomUUID())));

        JobSearchPageResponse result = service.search(request("java"));

        assertThat(result.getAmount()).isEqualTo(502);
        assertThat(result.getContent()).hasSize(10);
    }

    @Test
    void fuzzyKeptOnlyWhenSemanticEmpty() {
        List<JobSummaryResponse> lexical = jobs(2);
        lexicalReturns(new JobSearchPageResponse(lexical, 2, true, "java"));
        semanticReturns(List.of());
        JobSearchPageResponse kept = service.search(request("jvaa"));
        assertThat(kept.isFuzzy()).isTrue();
        assertThat(kept.getDidYouMean()).isEqualTo("java");

        semanticReturns(List.of(job(UUID.randomUUID())));
        JobSearchPageResponse dropped = service.search(request("jvaa"));
        assertThat(dropped.isFuzzy()).isFalse();
        assertThat(dropped.getDidYouMean()).isNull();
    }

    @Test
    void semanticFailureReturnsLexical() {
        List<JobSummaryResponse> lexical = jobs(3);
        lexicalReturns(JobSearchPageResponse.exact(lexical, 3));
        when(embeddings.embed(anyString())).thenReturn(Optional.of(new float[]{1f}));
        when(vectors.nearest(any(), anyString(), anyInt(), anyDouble())).thenThrow(new RuntimeException("db down"));

        JobSearchPageResponse result = service.search(request("java"));

        assertThat(result.getContent()).extracting(JobSummaryResponse::id)
                .containsExactlyElementsOf(lexical.stream().map(JobSummaryResponse::id).toList());
        assertThat(result.getAmount()).isEqualTo(3);
    }

    @Test
    void embeddingUnavailableOnDeepPageRequeriesLexical() {
        lexicalReturns(JobSearchPageResponse.exact(jobs(100), 500));
        when(embeddings.embed(anyString())).thenReturn(Optional.empty());
        JobSearchRequest request = request("java");
        request.setPage(20);

        service.search(request);

        verify(es).searchRange(any(), eq(0L), eq(100));
        verify(es).search(any());
    }

    @Test
    void notAppliedForExactSortOrDisabled() {
        lexicalReturns(JobSearchPageResponse.exact(List.of(), 0));
        JobSearchRequest exact = request("java");
        exact.setExact(true);
        service.search(exact);
        JobSearchRequest sorted = request("java");
        sorted.setSortBy("posted_date");
        service.search(sorted);
        JobSearchRequest defaultSort = request("java");
        defaultSort.setSortBy(null);
        service.search(defaultSort);
        new HybridSearchService(es, vectors, embeddings, false, 100, 100, 0.6, 60).search(request("java"));
        service.search(request(" "));

        verify(embeddings, never()).embed(anyString());
    }

    @Test
    void vectorModePagesSemanticOnly() {
        List<JobSummaryResponse> semantic = jobs(12);
        semanticReturns(semantic);
        JobSearchRequest request = request("java");
        request.setPage(2);

        JobSearchPageResponse result = service.searchHybrid(request, HybridSearchService.Mode.VECTOR);

        assertThat(result.getAmount()).isEqualTo(12);
        assertThat(result.getContent()).hasSize(2);
        verify(es, never()).search(any());
        verify(es, never()).searchRange(any(), anyLong(), anyInt());
    }

    @Test
    void pagePastFusedHeadContinuesWithLexicalTail() {
        List<JobSummaryResponse> lexical = jobs(100);
        lexicalReturns(JobSearchPageResponse.exact(lexical, 500));
        JobSummaryResponse semanticOnly = job(UUID.randomUUID());
        semanticReturns(List.of(lexical.get(0), semanticOnly));
        // Fused head = 101 jobs; page 11 (size 10) = head[100] + 9 lexical jobs from offset 100.
        List<JobSummaryResponse> tail = new ArrayList<>(List.of(lexical.get(5)));
        tail.addAll(jobs(20));
        when(es.searchRange(any(), eq(100L), anyInt())).thenReturn(JobSearchPageResponse.exact(tail, 500));
        JobSearchRequest request = request("java");
        request.setPage(11);

        JobSearchPageResponse result = service.search(request);

        assertThat(result.getAmount()).isEqualTo(501);
        assertThat(result.getContent()).hasSize(10);
        assertThat(result.getContent()).extracting(JobSummaryResponse::id)
                .doesNotContain(lexical.get(5).id())
                .contains(tail.get(1).id());
        verify(es).searchRange(any(), eq(100L), anyInt());

        request.setPage(13);
        when(es.searchRange(any(), eq(119L), anyInt())).thenReturn(JobSearchPageResponse.exact(jobs(10), 500));
        assertThat(service.search(request).getContent()).hasSize(10);
        verify(es).searchRange(any(), eq(119L), anyInt());
    }
}
