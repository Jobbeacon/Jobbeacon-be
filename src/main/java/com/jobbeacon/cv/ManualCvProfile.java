package com.jobbeacon.cv;

import com.jobbeacon.dto.cv.CvParsedPayload.Education;
import com.jobbeacon.dto.cv.CvParsedPayload.Experience;
import com.jobbeacon.exception.base.BadRequestException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * A CV profile typed in by the user, brought to the shape an uploaded CV is stored in: the same date format (yyyy-MM,
 * read with the extraction's own parser) and, when the user leaves it out, the total experience computed the same way
 * (overlapping jobs counted once).
 */
public final class ManualCvProfile {

    static final String INVALID_DATE = "cv_profile_invalid_date";
    static final String END_BEFORE_START = "cv_profile_end_before_start";

    /** What the user submitted; every field may be blank. */
    public record Input(
            String currentTitle,
            String summary,
            Integer totalMonthsExperience,
            List<ExperienceInput> experiences,
            List<EducationInput> educations) {
    }

    public record ExperienceInput(String title, String company, String startDate, String endDate, Boolean current,
                                  String description) {
    }

    public record EducationInput(String school, String degree, String major, String startDate, String endDate) {
    }

    /** Ready to store in {@code cv_profile}. */
    public record Normalized(
            String currentTitle,
            String summary,
            Integer totalMonthsExperience,
            List<Experience> experiences,
            List<Education> educations) {
    }

    private ManualCvProfile() {
    }

    /**
     * @param today the month "current" jobs run until
     * @throws BadRequestException {@code cv_profile_invalid_date} for a date the parser can't read,
     *                             {@code cv_profile_end_before_start} for a job that ends before it starts
     */
    public static Normalized normalize(Input input, YearMonth today) {
        List<Experience> experiences = new ArrayList<>();
        List<CvPostProcessor.Interval> intervals = new ArrayList<>();
        for (ExperienceInput experience : orEmpty(input.experiences())) {
            if (experience == null || (blank(experience.title()) && blank(experience.company()))) {
                continue;
            }
            boolean current = Boolean.TRUE.equals(experience.current());
            YearMonth start = date(experience.startDate(), false);
            YearMonth end = current ? null : date(experience.endDate(), true);
            if (start != null && end != null && end.isBefore(start)) {
                throw new BadRequestException(END_BEFORE_START);
            }
            YearMonth until = current ? today : end;
            if (start != null && until != null && !until.isBefore(start)) {
                intervals.add(new CvPostProcessor.Interval(start, until));
            }
            experiences.add(new Experience(trim(experience.title()), trim(experience.company()),
                    DateRangeNormalizer.format(start), DateRangeNormalizer.format(end), current,
                    trim(experience.description()), List.of()));
        }

        List<Education> educations = new ArrayList<>();
        for (EducationInput education : orEmpty(input.educations())) {
            if (education == null || (blank(education.school()) && blank(education.degree())
                    && blank(education.major()))) {
                continue;
            }
            educations.add(new Education(trim(education.school()), trim(education.degree()), trim(education.major()),
                    DateRangeNormalizer.format(date(education.startDate(), false)),
                    DateRangeNormalizer.format(date(education.endDate(), true))));
        }

        Integer total = input.totalMonthsExperience() != null && input.totalMonthsExperience() >= 0
                ? input.totalMonthsExperience()
                : intervals.isEmpty() ? null : CvPostProcessor.mergedMonths(intervals);
        return new Normalized(trim(input.currentTitle()), trim(input.summary()), total, experiences, educations);
    }

    /** Blank means "not given"; anything else must be a date the extraction parser reads (2023-01, 01/2023, 2023). */
    private static YearMonth date(String value, boolean endOfRange) {
        if (blank(value) || DateRangeNormalizer.isPresent(value)) {
            return null;
        }
        Optional<YearMonth> parsed = DateRangeNormalizer.parse(value, endOfRange);
        if (parsed.isEmpty()) {
            throw new BadRequestException(INVALID_DATE);
        }
        return parsed.get();
    }

    private static <T> List<T> orEmpty(List<T> values) {
        return values == null ? List.of() : values;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String trim(String value) {
        return blank(value) ? null : value.strip();
    }
}
