package com.jobbeacon.controller;

import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jobbeacon.dto.response.CompanySuggestion;
import com.jobbeacon.dto.response.JobSuggestResponse;
import com.jobbeacon.dto.response.SkillSuggestion;
import com.jobbeacon.dto.response.TitleSuggestion;
import com.jobbeacon.repository.UserRepository;
import com.jobbeacon.service.JobFacetService;
import com.jobbeacon.service.JobService;
import com.jobbeacon.service.JobSuggestService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.jpa.mapping.JpaMetamodelMappingContext;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(JobController.class)
@AutoConfigureMockMvc(addFilters = false)
class JobControllerSuggestTest {

    private static final UUID SKILL_ID = UUID.fromString("0190a1b2-0000-7000-8000-000000000001");
    private static final UUID COMPANY_ID = UUID.fromString("0190a1b2-0000-7000-8000-000000000002");

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private JobService jobService;
    @MockBean
    private JobFacetService jobFacetService;
    @MockBean
    private JobSuggestService jobSuggestService;
    // Needed by beans @WebMvcTest still loads: AdminAccessInterceptor and @EnableJpaAuditing on the application class.
    @MockBean
    private UserRepository userRepository;
    @MockBean
    private JpaMetamodelMappingContext jpaMetamodelMappingContext;

    @Test
    void suggestIsRoutedToSuggestServiceAndSerializedSnakeCase() throws Exception {
        when(jobSuggestService.suggest("ke", null)).thenReturn(new JobSuggestResponse(
                List.of(new TitleSuggestion("Kế toán tổng hợp", 3)),
                List.of(new SkillSuggestion(SKILL_ID, "Kế toán", 7)),
                List.of(new CompanySuggestion(COMPANY_ID, "FPT Software", "https://cdn/fpt.png", 2))));

        mockMvc.perform(get("/api/v1/jobs/suggest").param("q", "ke"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(200))
                .andExpect(jsonPath("$.data.titles[0].text").value("Kế toán tổng hợp"))
                .andExpect(jsonPath("$.data.titles[0].count").value(3))
                .andExpect(jsonPath("$.data.skills[0].id").value(SKILL_ID.toString()))
                .andExpect(jsonPath("$.data.skills[0].name").value("Kế toán"))
                .andExpect(jsonPath("$.data.skills[0].count").value(7))
                .andExpect(jsonPath("$.data.companies[0].id").value(COMPANY_ID.toString()))
                .andExpect(jsonPath("$.data.companies[0].logo_url").value("https://cdn/fpt.png"))
                .andExpect(jsonPath("$.data.companies[0].count").value(2));

        verify(jobSuggestService).suggest("ke", null);
        verifyNoInteractions(jobService);
    }

    @Test
    void sizeParamIsPassedThrough() throws Exception {
        when(jobSuggestService.suggest("java", 8)).thenReturn(JobSuggestResponse.empty());

        mockMvc.perform(get("/api/v1/jobs/suggest").param("q", "java").param("size", "8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.titles").isEmpty())
                .andExpect(jsonPath("$.data.skills").isEmpty())
                .andExpect(jsonPath("$.data.companies").isEmpty());

        verify(jobSuggestService).suggest("java", 8);
    }

    @Test
    void missingQueryStillAnswersOk() throws Exception {
        when(jobSuggestService.suggest(isNull(), isNull())).thenReturn(JobSuggestResponse.empty());

        mockMvc.perform(get("/api/v1/jobs/suggest"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.companies").isEmpty());

        verifyNoInteractions(jobService);
    }
}
