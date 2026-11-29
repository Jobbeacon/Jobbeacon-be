package com.jobbeacon.assistant;

import com.jobbeacon.assistant.dto.AssistantRequest;
import com.jobbeacon.assistant.dto.CvReviewResponse;
import com.jobbeacon.assistant.dto.InterviewQuestionsResponse;
import com.jobbeacon.assistant.dto.JobMatchResponse;
import com.jobbeacon.dto.response.ResponseGeneral;
import com.jobbeacon.security.GatewayHeaders;
import com.jobbeacon.service.UserService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The job assistant for the signed-in user. Under /me rather than /jobs: the gateway lets anyone GET /jobs/**,
 * while these need to know who is asking. A user without a CV gets 400 cv_required.
 */
@RestController
@RequestMapping("/api/v1/me/jobs/{jobId}")
@RequiredArgsConstructor
public class JobAssistantController {

    private final AssistantContextLoader contextLoader;
    private final InterviewQuestionService interviewQuestionService;
    private final CvReviewService cvReviewService;
    private final UserService userService;

    @GetMapping("/match")
    public ResponseGeneral<JobMatchResponse> match(
            @RequestHeader(GatewayHeaders.USER_ID) String uid,
            @PathVariable UUID jobId
    ) {
        return ResponseGeneral.ofSuccess("success", contextLoader.match(userService.getUserId(uid), jobId));
    }

    @PostMapping("/interview-questions")
    public ResponseGeneral<InterviewQuestionsResponse> interviewQuestions(
            @RequestHeader(GatewayHeaders.USER_ID) String uid,
            @PathVariable UUID jobId,
            @RequestBody(required = false) AssistantRequest request
    ) {
        return ResponseGeneral.ofSuccess("success",
                interviewQuestionService.questions(userService.getUserId(uid), jobId, orDefault(request)));
    }

    @PostMapping("/cv-review")
    public ResponseGeneral<CvReviewResponse> cvReview(
            @RequestHeader(GatewayHeaders.USER_ID) String uid,
            @PathVariable UUID jobId,
            @RequestBody(required = false) AssistantRequest request
    ) {
        return ResponseGeneral.ofSuccess("success",
                cvReviewService.review(userService.getUserId(uid), jobId, orDefault(request)));
    }

    private static AssistantRequest orDefault(AssistantRequest request) {
        return request == null ? AssistantRequest.DEFAULT : request;
    }
}
