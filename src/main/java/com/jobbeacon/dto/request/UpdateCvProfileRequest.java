package com.jobbeacon.dto.request;

import com.jobbeacon.cv.ManualCvProfile;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * The CV profile typed in by the user ({@code PUT /api/v1/me/cv-profile}). Every field replaces the stored one, so
 * the form sends them all. Dates accept what the CV parser reads (2023-01, 01/2023, 2023); "current" jobs leave
 * {@code end_date} empty.
 */
public record UpdateCvProfileRequest(
        @Size(max = 255, message = "cv_profile_invalid") String currentTitle,
        @Size(max = 3000, message = "cv_profile_invalid") String summary,
        @Min(value = 0, message = "cv_profile_invalid") @Max(value = 720, message = "cv_profile_invalid")
        Integer totalMonthsExperience,
        @Size(max = 20, message = "cv_profile_invalid") List<@Valid Experience> experiences,
        @Size(max = 10, message = "cv_profile_invalid") List<@Valid Education> educations
) {

    public record Experience(
            @Size(max = 255, message = "cv_profile_invalid") String title,
            @Size(max = 255, message = "cv_profile_invalid") String company,
            @Size(max = 20, message = "cv_profile_invalid") String startDate,
            @Size(max = 20, message = "cv_profile_invalid") String endDate,
            Boolean current,
            @Size(max = 4000, message = "cv_profile_invalid") String description) {
    }

    public record Education(
            @Size(max = 255, message = "cv_profile_invalid") String school,
            @Size(max = 255, message = "cv_profile_invalid") String degree,
            @Size(max = 255, message = "cv_profile_invalid") String major,
            @Size(max = 20, message = "cv_profile_invalid") String startDate,
            @Size(max = 20, message = "cv_profile_invalid") String endDate) {
    }

    public ManualCvProfile.Input toInput() {
        return new ManualCvProfile.Input(
                currentTitle,
                summary,
                totalMonthsExperience,
                experiences == null ? List.of() : experiences.stream()
                        .map(e -> e == null ? null : new ManualCvProfile.ExperienceInput(
                                e.title(), e.company(), e.startDate(), e.endDate(), e.current(), e.description()))
                        .toList(),
                educations == null ? List.of() : educations.stream()
                        .map(e -> e == null ? null : new ManualCvProfile.EducationInput(
                                e.school(), e.degree(), e.major(), e.startDate(), e.endDate()))
                        .toList());
    }
}
