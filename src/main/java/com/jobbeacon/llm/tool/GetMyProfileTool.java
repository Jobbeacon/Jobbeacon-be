package com.jobbeacon.llm.tool;

import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import com.jobbeacon.dto.cv.CvParsedPayload;
import com.jobbeacon.entity.CvProfile;
import com.jobbeacon.entity.CvSkillMapping;
import com.jobbeacon.entity.Province;
import com.jobbeacon.entity.Skill;
import com.jobbeacon.entity.UserJobPreference;
import com.jobbeacon.repository.CvProfileRepository;
import com.jobbeacon.repository.CvSkillMappingRepository;
import com.jobbeacon.repository.UserJobPreferenceRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The signed-in user's CV profile and job preferences, so the model can search "jobs that fit me" without asking
 * again for what the user already told the platform. Only what helps a search is returned: no contact details.
 */
@Component
@RequiredArgsConstructor
public class GetMyProfileTool implements LlmTool {

    public static final String NAME = "get_my_profile";

    private static final int SUMMARY_CHARS = 400;
    private static final int MAX_SKILLS = 30;
    private static final int MAX_EXPERIENCES = 3;

    private final CvProfileRepository cvProfileRepository;
    private final CvSkillMappingRepository cvSkillMappingRepository;
    private final UserJobPreferenceRepository preferenceRepository;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public FunctionDeclaration declaration() {
        return FunctionDeclaration.builder()
                .name(NAME)
                .description("Lấy hồ sơ của người dùng đang chat: CV (chức danh, số năm kinh nghiệm, kỹ năng, kinh "
                        + "nghiệm gần đây) và nguyện vọng tìm việc (vị trí, tỉnh/thành, mức lương, hình thức). "
                        + "Dùng khi người dùng nói \"việc hợp với tôi\", \"theo CV của tôi\" hoặc không nêu tiêu chí "
                        + "mà có thể đã khai trong hồ sơ.")
                .parameters(Schema.builder().type(Type.Known.OBJECT).properties(Map.of()).build())
                .build();
    }

    @Override
    public Object execute(Map<String, Object> args) {
        throw new IllegalArgumentException("get_my_profile needs the signed-in user");
    }

    @Override
    @Transactional(readOnly = true)
    public Object execute(ToolContext context, Map<String, Object> args) {
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("cv", cvProfileRepository.findByUserId(context.userId()).map(this::cv).orElse(null));
        profile.put("preferences", preferenceRepository.findByUserId(context.userId()).map(this::preferences)
                .orElse(null));
        if (profile.get("cv") == null && profile.get("preferences") == null) {
            profile.put("note", "Người dùng chưa có CV và chưa khai nguyện vọng. Có thể gợi ý tải CV ở trang Hồ sơ.");
        }
        return profile;
    }

    @Override
    public Map<String, Object> compact(Map<String, Object> result) {
        // Small, and the model keeps using it for later searches of the session.
        return result;
    }

    private Map<String, Object> cv(CvProfile cv) {
        Map<String, Object> result = new LinkedHashMap<>();
        LlmToolArgs.putIfNotNull(result, "current_title", cv.getCurrentTitle());
        LlmToolArgs.putIfNotNull(result, "total_months_experience", cv.getTotalMonthsExperience());
        LlmToolArgs.putIfNotNull(result, "summary", LlmToolArgs.truncate(cv.getSummary(), SUMMARY_CHARS));
        List<String> skills = cvSkillMappingRepository.findByIdCvProfileId(cv.getId()).stream()
                .map(CvSkillMapping::getSkill)
                .filter(Objects::nonNull)
                .map(Skill::getName)
                .filter(name -> name != null && !name.isBlank())
                .distinct()
                .limit(MAX_SKILLS)
                .toList();
        if (!skills.isEmpty()) {
            result.put("skills", skills);
        }
        List<CvParsedPayload.Experience> experiences = cv.getExperiences() == null ? List.of() : cv.getExperiences();
        List<String> recent = experiences.stream()
                .filter(Objects::nonNull)
                .limit(MAX_EXPERIENCES)
                .map(experience -> join(experience.title(), experience.company(),
                        period(experience.startDate(), experience.endDate(), experience.current())))
                .filter(text -> !text.isBlank())
                .toList();
        if (!recent.isEmpty()) {
            result.put("recent_experiences", recent);
        }
        return result;
    }

    private Map<String, Object> preferences(UserJobPreference preference) {
        Map<String, Object> result = new LinkedHashMap<>();
        putIfNotEmpty(result, "desired_titles", preference.getDesiredTitles());
        putIfNotEmpty(result, "provinces", preference.getProvinces().stream()
                .map(Province::getNameLocal)
                .filter(Objects::nonNull)
                .sorted()
                .toList());
        putIfNotEmpty(result, "employment_types", preference.getEmploymentTypes());
        LlmToolArgs.putIfNotNull(result, "expected_salary_min", preference.getExpectedSalaryMin());
        LlmToolArgs.putIfNotNull(result, "expected_salary_max", preference.getExpectedSalaryMax());
        if (preference.getExpectedSalaryMin() != null || preference.getExpectedSalaryMax() != null) {
            LlmToolArgs.putCurrencyIfNotDefault(result,
                    preference.getCurrency() == null ? null : preference.getCurrency().name());
            LlmToolArgs.putIfNotNull(result, "salary_period",
                    preference.getSalaryPeriod() == null ? null : preference.getSalaryPeriod().name());
        }
        result.put("remote_ok", preference.isRemoteOk());
        result.put("open_to_work", preference.isOpenToWork());
        return result;
    }

    private static void putIfNotEmpty(Map<String, Object> map, String key, List<String> values) {
        if (values != null && !values.isEmpty()) {
            map.put(key, values);
        }
    }

    private static String period(String start, String end, boolean current) {
        if (start == null && end == null) {
            return null;
        }
        return (start == null ? "?" : start) + " - " + (current ? "nay" : end == null ? "?" : end);
    }

    private static String join(String... parts) {
        StringBuilder text = new StringBuilder();
        for (String part : parts) {
            if (part != null && !part.isBlank()) {
                if (!text.isEmpty()) {
                    text.append(" · ");
                }
                text.append(part.strip());
            }
        }
        return text.toString();
    }
}
