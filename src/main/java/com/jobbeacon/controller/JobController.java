package com.jobbeacon.controller;

import com.jobbeacon.dto.request.JobSearchRequest;
import com.jobbeacon.dto.response.FacetItemResponse;
import com.jobbeacon.dto.response.JobFacetsResponse;
import com.jobbeacon.dto.response.JobSuggestResponse;
import com.jobbeacon.dto.response.ResponseGeneral;
import com.jobbeacon.service.JobFacetService;
import com.jobbeacon.service.JobService;
import com.jobbeacon.service.JobSuggestService;
import com.jobbeacon.utils.JsonUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/jobs")
@RequiredArgsConstructor
public class JobController {

    private final JobService jobService;
    private final JobFacetService jobFacetService;
    private final JobSuggestService jobSuggestService;

    @GetMapping
    public ResponseGeneral<?> searchJobs(@RequestParam Map<String, Object> params){
        JobSearchRequest jobSearchRequest = JsonUtils.convert(params, JobSearchRequest.class);
        return jobService.searchJobs(jobSearchRequest);
    }

    /** Ghim bản đồ cho các job khớp cùng bộ lọc với GET /jobs, thêm bbox để chỉ lấy trong khung đang nhìn. */
    @GetMapping("/map")
    public ResponseGeneral<?> jobMap(@RequestParam Map<String, Object> params) {
        return jobService.getJobMap(JsonUtils.convert(params, JobSearchRequest.class));
    }

    @GetMapping("/facets")
    public ResponseGeneral<JobFacetsResponse> facets() {
        return ResponseGeneral.ofSuccess(
                "success",
                new JobFacetsResponse(jobFacetService.rootCategories(), jobFacetService.skillsInUse())
        );
    }

    @GetMapping("/sources")
    public ResponseGeneral<List<FacetItemResponse>> sources() {
        return ResponseGeneral.ofSuccess("success", jobFacetService.sourcesInUse());
    }

    @GetMapping("/suggest")
    public ResponseGeneral<JobSuggestResponse> suggest(@RequestParam(value = "q", required = false) String q,
                                                       @RequestParam(value = "size", required = false) Integer size) {
        return ResponseGeneral.ofSuccess("success", jobSuggestService.suggest(q, size));
    }

    @GetMapping("/{jobId}")
    public ResponseGeneral<?> getJobDetail(@PathVariable("jobId") UUID jobId){
        return jobService.getJobDetail(jobId);
    }
}
