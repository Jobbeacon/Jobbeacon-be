package com.jobbeacon.assistant;

import com.jobbeacon.assistant.SkillMatchRepository.Demand;
import com.jobbeacon.assistant.SkillMatchRepository.JobSkillRow;
import com.jobbeacon.assistant.dto.JobMatchResponse;
import com.jobbeacon.dto.cv.CvParsedPayload;
import com.jobbeacon.entity.Category;
import com.jobbeacon.entity.CvProfile;
import com.jobbeacon.entity.CvSkillMapping;
import com.jobbeacon.entity.Job;
import com.jobbeacon.entity.Skill;
import com.jobbeacon.exception.base.BadRequestException;
import com.jobbeacon.exception.base.NotFoundException;
import com.jobbeacon.repository.CvProfileRepository;
import com.jobbeacon.repository.CvSkillMappingRepository;
import com.jobbeacon.repository.JobRepository;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.jsoup.Jsoup;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Loads the job and the user's CV, computes the match, and writes both as short texts for the prompts. */
@Component
@RequiredArgsConstructor
public class AssistantContextLoader {

    static final String CV_REQUIRED = "cv_required";
    private static final String JOB_NOT_FOUND = "job_not_found";

    private static final int JOB_DESCRIPTION_CHARS = 2500;
    private static final int CV_SUMMARY_CHARS = 800;
    private static final int EXPERIENCE_DESCRIPTION_CHARS = 500;
    private static final int MAX_EXPERIENCES = 6;
    private static final int MAX_EDUCATIONS = 3;

    private final JobRepository jobRepository;
    private final CvProfileRepository cvProfileRepository;
    private final CvSkillMappingRepository cvSkillMappingRepository;
    private final SkillMatchRepository skillMatchRepository;
    private final AssistantProperties properties;

    /** The match alone, for the job page. */
    @Transactional(readOnly = true)
    public JobMatchResponse match(UUID userId, UUID jobId) {
        Job job = job(jobId);
        return match(job, cv(userId));
    }

    @Transactional(readOnly = true)
    public AssistantContext load(UUID userId, UUID jobId) {
        Job job = job(jobId);
        CvProfile cv = cv(userId);
        List<CvSkillMapping> cvSkills = cvSkillMappingRepository.findByIdCvProfileId(cv.getId());
        Instant version = cv.getUpdatedAt() != null ? cv.getUpdatedAt() : cv.getCreatedAt();
        return new AssistantContext(
                userId,
                jobId,
                job.getTitle(),
                job.getSkills().stream().map(Skill::getName).sorted().toList(),
                jobText(job),
                cvText(cv, cvSkills),
                CvQuotes.of(cvQuoteSource(cv)),
                match(job, cv),
                version);
    }

    private JobMatchResponse match(Job job, CvProfile cv) {
        List<JobSkillRow> rows = skillMatchRepository.jobSkillsAgainstCv(job.getId(), cv.getId());
        Demand demand = skillMatchRepository.demand(job.getId(),
                rows.stream().filter(row -> !row.inCv()).map(JobSkillRow::skillId).toList());
        int haveMonths = cv.getTotalMonthsExperience() == null ? 0 : cv.getTotalMonthsExperience();
        return JobMatchCalculator.calculate(rows, demand, properties.relatedSkillMinSimilarity(),
                job.getExperienceMonths(), haveMonths);
    }

    private Job job(UUID jobId) {
        return jobRepository.findDetailById(jobId).orElseThrow(() -> new NotFoundException(JOB_NOT_FOUND));
    }

    private CvProfile cv(UUID userId) {
        return cvProfileRepository.findByUserId(userId).orElseThrow(() -> new BadRequestException(CV_REQUIRED));
    }

    static String jobText(Job job) {
        StringBuilder text = new StringBuilder();
        line(text, "Title", job.getTitle());
        line(text, "Company", job.getCompany() == null ? null : job.getCompany().getName());
        line(text, "Categories", job.getCategories().stream().map(Category::getName).sorted()
                .collect(Collectors.joining(", ")));
        line(text, "Required skills", job.getSkills().stream().map(Skill::getName).sorted()
                .collect(Collectors.joining(", ")));
        Integer months = job.getExperienceMonths();
        line(text, "Experience required", months == null || months <= 0 ? "not stated" : months + " months");
        line(text, "Employment type", job.getEmploymentType());
        line(text, "Locations", job.getLocation() == null ? null : String.join("; ", job.getLocation()));
        line(text, "Description", shorten(plain(job.getDescription()), JOB_DESCRIPTION_CHARS));
        return text.toString();
    }

    static String cvText(CvProfile cv, List<CvSkillMapping> skills) {
        StringBuilder text = new StringBuilder();
        line(text, "Current title", cv.getCurrentTitle());
        line(text, "Total experience", cv.getTotalMonthsExperience() == null
                ? "unknown" : cv.getTotalMonthsExperience() + " months");
        line(text, "Summary", shorten(cv.getSummary(), CV_SUMMARY_CHARS));
        line(text, "Skills", skills.stream()
                .filter(skill -> skill.getSkill() != null)
                .map(skill -> skill.getSkill().getName()
                        + (skill.getExperienceMonths() == null ? "" : " (" + skill.getExperienceMonths() + " months)"))
                .sorted()
                .collect(Collectors.joining(", ")));
        List<CvParsedPayload.Experience> experiences = cv.getExperiences() == null ? List.of() : cv.getExperiences();
        if (!experiences.isEmpty()) {
            text.append("Experience:\n");
            experiences.stream().limit(MAX_EXPERIENCES).forEach(experience -> text
                    .append("- ").append(Objects.toString(experience.title(), "?"))
                    .append(" at ").append(Objects.toString(experience.company(), "?"))
                    .append(" (").append(Objects.toString(experience.startDate(), "?")).append(" - ")
                    .append(experience.current() ? "present" : Objects.toString(experience.endDate(), "?"))
                    .append("): ").append(shorten(Objects.toString(experience.description(), ""),
                            EXPERIENCE_DESCRIPTION_CHARS))
                    .append('\n'));
        }
        List<CvParsedPayload.Education> educations = cv.getEducations() == null ? List.of() : cv.getEducations();
        if (!educations.isEmpty()) {
            text.append("Education:\n");
            educations.stream().limit(MAX_EDUCATIONS).forEach(education -> text
                    .append("- ").append(Objects.toString(education.degree(), ""))
                    .append(' ').append(Objects.toString(education.major(), ""))
                    .append(", ").append(Objects.toString(education.school(), "")).append('\n'));
        }
        return text.toString();
    }

    /** All of the CV's own wording, untruncated: what a quote is checked against. */
    static String cvQuoteSource(CvProfile cv) {
        StringBuilder text = new StringBuilder(Objects.toString(cv.getCurrentTitle(), ""))
                .append('\n').append(Objects.toString(cv.getSummary(), ""));
        if (cv.getExperiences() != null) {
            cv.getExperiences().forEach(experience -> text.append('\n')
                    .append(Objects.toString(experience.title(), "")).append('\n')
                    .append(Objects.toString(experience.company(), "")).append('\n')
                    .append(Objects.toString(experience.description(), "")));
        }
        if (cv.getEducations() != null) {
            cv.getEducations().forEach(education -> text.append('\n')
                    .append(Objects.toString(education.degree(), "")).append(' ')
                    .append(Objects.toString(education.major(), "")).append(' ')
                    .append(Objects.toString(education.school(), "")));
        }
        return text.toString();
    }

    private static void line(StringBuilder text, String label, String value) {
        if (value != null && !value.isBlank()) {
            text.append(label).append(": ").append(value.strip()).append('\n');
        }
    }

    private static String plain(String html) {
        return html == null ? null : Jsoup.parse(html).text();
    }

    private static String shorten(String text, int max) {
        if (text == null) {
            return null;
        }
        String stripped = text.strip();
        return stripped.length() <= max ? stripped : stripped.substring(0, max) + "…";
    }
}
