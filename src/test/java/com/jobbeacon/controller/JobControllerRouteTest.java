package com.jobbeacon.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jobbeacon.dto.response.JobMapResponse;
import com.jobbeacon.dto.response.ResponseGeneral;
import com.jobbeacon.service.JobFacetService;
import com.jobbeacon.service.JobService;
import com.jobbeacon.service.JobSuggestService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class JobControllerRouteTest {

  private final JobService jobService = mock(JobService.class);
  private final MockMvc mvc = MockMvcBuilders
      .standaloneSetup(new JobController(jobService, mock(JobFacetService.class), mock(JobSuggestService.class)))
      .build();

  @Test
  void mapIsNotTakenForAJobId() throws Exception {
    when(jobService.getJobMap(any())).thenReturn(ResponseGeneral.ofSuccess("success", new JobMapResponse(List.of(), 0, 0)));

    mvc.perform(get("/api/v1/jobs/map").param("bbox", "105.7,20.9,106.0,21.2")).andExpect(status().isOk());

    verify(jobService).getJobMap(any());
    verify(jobService, never()).getJobDetail(any());
  }
}
