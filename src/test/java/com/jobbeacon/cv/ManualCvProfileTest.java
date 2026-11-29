package com.jobbeacon.cv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.jobbeacon.cv.ManualCvProfile.EducationInput;
import com.jobbeacon.cv.ManualCvProfile.ExperienceInput;
import com.jobbeacon.cv.ManualCvProfile.Input;
import com.jobbeacon.cv.ManualCvProfile.Normalized;
import com.jobbeacon.dto.cv.CvParsedPayload.Experience;
import com.jobbeacon.exception.base.BadRequestException;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ManualCvProfileTest {

  private static final YearMonth TODAY = YearMonth.of(2026, 11);

  @Test
  void datesAreStoredLikeAnUploadedCvsAndOverlappingJobsCountOnce() {
    Normalized profile = ManualCvProfile.normalize(new Input(
        "  Data Analyst ", " ", null,
        List.of(
            new ExperienceInput("Data Analyst", "Ngân hàng ABC", "01/2025", "hiện tại", true, " Dashboards "),
            new ExperienceInput("Freelance", null, "2024-07", "2025-03", false, null),
            new ExperienceInput("Intern", "XYZ", "2023", "2023", false, null)),
        List.of()), TODAY);

    assertThat(profile.currentTitle()).isEqualTo("Data Analyst");
    assertThat(profile.summary()).isNull();
    assertThat(profile.experiences()).extracting(Experience::startDate, Experience::endDate, Experience::current)
        .containsExactly(
            tuple("2025-01", null, true),
            tuple("2024-07", "2025-03", false),
            tuple("2023-01", "2023-12", false));
    assertThat(profile.experiences().get(0).description()).isEqualTo("Dashboards");
    // 2024-07..2026-11 merged (29 months) + all of 2023 (12 months).
    assertThat(profile.totalMonthsExperience()).isEqualTo(41);
  }

  @Test
  void aTotalGivenByTheUserWinsAndEmptyEntriesAreDropped() {
    Normalized profile = ManualCvProfile.normalize(new Input(null, null, 18,
        Arrays.asList(new ExperienceInput(" ", "", "2020-01", null, false, "x"), null),
        List.of(new EducationInput(" ", null, " ", "2017", "2021"),
            new EducationInput("Đại học Bách khoa", "Kỹ sư", "CNTT", "2017", "2022"))), TODAY);

    assertThat(profile.totalMonthsExperience()).isEqualTo(18);
    assertThat(profile.experiences()).isEmpty();
    assertThat(profile.educations()).singleElement().satisfies(education -> {
      assertThat(education.startDate()).isEqualTo("2017-01");
      assertThat(education.endDate()).isEqualTo("2022-12");
    });
  }

  @Test
  void noDatedJobLeavesTheTotalUnknown() {
    Normalized profile = ManualCvProfile.normalize(new Input(null, null, null,
        List.of(new ExperienceInput("Sales", "ABC", null, null, false, null)), null), TODAY);

    assertThat(profile.totalMonthsExperience()).isNull();
    assertThat(profile.experiences()).hasSize(1);
  }

  @Test
  void unreadableDatesAndJobsEndingBeforeTheyStartAreRejected() {
    assertThatThrownBy(() -> ManualCvProfile.normalize(new Input(null, null, null,
        List.of(new ExperienceInput("Dev", null, "last spring", null, false, null)), null), TODAY))
        .isInstanceOf(BadRequestException.class)
        .hasFieldOrPropertyWithValue("code", "cv_profile_invalid_date");

    assertThatThrownBy(() -> ManualCvProfile.normalize(new Input(null, null, null,
        List.of(new ExperienceInput("Dev", null, "2024-05", "2023-01", false, null)), null), TODAY))
        .isInstanceOf(BadRequestException.class)
        .hasFieldOrPropertyWithValue("code", "cv_profile_end_before_start");
  }
}
