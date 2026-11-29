package com.jobbeacon.assistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobbeacon.assistant.CvReviewService.DraftGap;
import com.jobbeacon.assistant.CvReviewService.DraftRewrite;
import com.jobbeacon.assistant.CvReviewService.DraftStrength;
import com.jobbeacon.assistant.InterviewQuestionService.DraftQuestion;
import com.jobbeacon.assistant.dto.CvReviewResponse;
import com.jobbeacon.assistant.dto.CvReviewResponse.Gap;
import com.jobbeacon.assistant.dto.InterviewQuestionsResponse;
import com.jobbeacon.assistant.dto.InterviewQuestionsResponse.Question;
import com.jobbeacon.assistant.dto.JobMatchResponse;
import com.jobbeacon.assistant.dto.JobMatchResponse.MissingSkill;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The checks that stand between the model's answer and the user: quotes must be real, skills must be the job's. */
class AssistantVerificationTest {

  private static final String CV = """
      Backend Developer
      Phát triển API thanh toán bằng Java và Spring Boot cho 2 triệu người dùng.
      Tối ưu truy vấn MySQL, giảm thời gian phản hồi.""";

  private final AssistantContext context = new AssistantContext(
      UUID.randomUUID(), UUID.randomUUID(), "Backend Engineer", List.of("Java", "Docker", "Kubernetes"),
      "job", "cv", CvQuotes.of(CV),
      new JobMatchResponse(60, 0.5, 1.0, List.of(), List.of(),
          List.of(new MissingSkill("Kubernetes", 0.5), new MissingSkill("Docker", 0.64)), null, 30, "category"),
      Instant.now());

  @Test
  void quotesAreCheckedIgnoringCaseSpacingAndPunctuationButNotWording() {
    CvQuotes quotes = CvQuotes.of(CV);

    assertThat(quotes.contains("phát triển API thanh toán  bằng JAVA và Spring Boot")).isTrue();
    assertThat(quotes.contains("Tối ưu truy vấn MySQL; giảm thời gian phản hồi!")).isTrue();
    assertThat(quotes.contains("Phát triển API thanh toán bằng Go")).isFalse();
    assertThat(quotes.contains("Phat trien API thanh toan bang Java")).isFalse();
    assertThat(quotes.contains("Java")).isFalse();
    assertThat(quotes.contains("truy vấn MySQ")).isFalse();
  }

  @Test
  void interviewQuestionsKeepOnlyRealQuotesAndTheJobsOwnSkills() {
    InterviewQuestionService.Draft draft = new InterviewQuestionService.Draft(List.of(
        new DraftQuestion("Technical", "How do you size a Kubernetes cluster?", "capacity", "explain", "kubernetes",
            null),
        new DraftQuestion("behavioral", "Tell me about the payment API.", "ownership", "STAR",
            "Java", "Phát triển API thanh toán bằng Java và Spring Boot"),
        new DraftQuestion("weird", "Why us?", null, null, null, "Led a team of 10 engineers at Google"),
        new DraftQuestion("role", " ", null, null, null, null)));

    InterviewQuestionsResponse response = InterviewQuestionService.verify(draft, context, "vi");

    assertThat(response.questions()).extracting(Question::type).containsExactly("technical", "behavioral", "role");
    // Only the technical question keeps its skill, spelled as the job spells it.
    assertThat(response.questions()).extracting(Question::skill).containsExactly("Kubernetes", null, null);
    assertThat(response.questions().get(1).basedOnCv()).isEqualTo("Phát triển API thanh toán bằng Java và Spring Boot");
    assertThat(response.questions().get(2).basedOnCv()).isNull();
    assertThat(response.unverifiedQuotesRemoved()).isEqualTo(1);
  }

  @Test
  void cvReviewDropsInventedEvidenceAndAdvisesOnlyOnMissingSkills() {
    CvReviewService.Draft draft = new CvReviewService.Draft(
        "Fits well.",
        List.of(
            new DraftStrength("Payments at scale", "API thanh toán bằng Java và Spring Boot cho 2 triệu người dùng"),
            new DraftStrength("Led 10 engineers", "Led a team of 10 engineers")),
        List.of(
            new DraftGap("docker", "Containerise a side project."),
            new DraftGap("Rust", "Learn Rust."),
            new DraftGap("Kubernetes", "Deploy it on a local cluster.")),
        List.of(
            new DraftRewrite("experience", "Tối ưu truy vấn MySQL, giảm thời gian phản hồi.",
                "Tối ưu truy vấn MySQL, giảm thời gian phản hồi [số liệu]%.", "Shows impact"),
            new DraftRewrite("summary", "Ten years of cloud experience", "Cloud expert", "Bold")),
        List.of("Java", "Java", "kubernetes", "CI/CD"));

    CvReviewResponse response = CvReviewService.verify(draft, context, "vi");

    assertThat(response.strengths()).singleElement()
        .satisfies(strength -> assertThat(strength.point()).isEqualTo("Payments at scale"));
    // In the match's order (by demand as computed there), with the match's spelling and share.
    assertThat(response.gaps()).extracting(Gap::skill).containsExactly("Kubernetes", "Docker");
    assertThat(response.gaps().get(1).demandShare()).isEqualTo(0.64);
    assertThat(response.rewrites()).singleElement()
        .satisfies(rewrite -> assertThat(rewrite.section()).isEqualTo("experience"));
    // Missing skills are not keywords to add, whatever their case.
    assertThat(response.keywords()).containsExactly("Java", "CI/CD");
    assertThat(response.unverifiedQuotesRemoved()).isEqualTo(2);
  }

  @Test
  void anEmptyOrMalformedDraftGivesAnEmptyAnswerRatherThanAnError() {
    assertThat(InterviewQuestionService.verify(null, context, "en").questions()).isEmpty();
    CvReviewResponse review = CvReviewService.verify(new CvReviewService.Draft(null, null, null, null, null),
        context, "en");
    assertThat(review.summary()).isNull();
    assertThat(review.gaps()).isEmpty();
  }
}
