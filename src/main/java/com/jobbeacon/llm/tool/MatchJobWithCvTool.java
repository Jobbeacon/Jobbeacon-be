package com.jobbeacon.llm.tool;

import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import com.jobbeacon.assistant.AssistantContextLoader;
import com.jobbeacon.assistant.dto.JobMatchResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * How the user's CV fits one job: the same score as the job page's assistant panel, computed with SQL and pgvector,
 * not by the LLM. Fails with {@code cv_required} when the user has no CV.
 */
@Component
@RequiredArgsConstructor
public class MatchJobWithCvTool implements LlmTool {

    public static final String NAME = "match_job_with_cv";

    private static final int MAX_SKILLS = 10;
    private static final String COMPACT_NOTE = "Đã rút gọn; gọi lại tool nếu cần chi tiết kỹ năng.";

    private final AssistantContextLoader contextLoader;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public FunctionDeclaration declaration() {
        return FunctionDeclaration.builder()
                .name(NAME)
                .description("Chấm mức độ phù hợp giữa CV của người dùng và một tin tuyển dụng (0-100, tính từ kỹ "
                        + "năng và số tháng kinh nghiệm): kỹ năng đã có, kỹ năng gần giống, kỹ năng còn thiếu. "
                        + "Dùng khi người dùng hỏi \"tôi có hợp tin này không\", \"tin nào hợp với tôi nhất\" hoặc "
                        + "muốn biết cần học thêm gì. Gọi một lần cho mỗi tin cần chấm.")
                .parameters(Schema.builder()
                        .type(Type.Known.OBJECT)
                        .properties(Map.of("jobId", Schema.builder()
                                .type(Type.Known.STRING)
                                .description("Id (UUID) của tin tuyển dụng, lấy từ kết quả search_jobs.")
                                .build()))
                        .required("jobId"))
                .build();
    }

    @Override
    public Object execute(Map<String, Object> args) {
        throw new IllegalArgumentException("match_job_with_cv needs the signed-in user");
    }

    @Override
    public Object execute(ToolContext context, Map<String, Object> args) {
        UUID jobId = LlmToolArgs.uuid(args, "jobId");
        JobMatchResponse match = contextLoader.match(context.userId(), jobId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("job_id", jobId.toString());
        result.put("score", match.score());
        LlmToolArgs.putIfNotNull(result, "required_months", match.requiredMonths());
        result.put("have_months", match.haveMonths());
        result.put("matched_skills", match.matchedSkills().stream()
                .map(JobMatchResponse.MatchedSkill::name)
                .limit(MAX_SKILLS)
                .toList());
        result.put("related_skills", match.relatedSkills().stream()
                .limit(MAX_SKILLS)
                .map(skill -> skill.required() + " (đã có " + skill.have() + ")")
                .toList());
        List<String> missing = match.missingSkills().stream()
                .sorted(Comparator.comparingDouble(JobMatchResponse.MissingSkill::demandShare).reversed())
                .limit(MAX_SKILLS)
                .map(JobMatchResponse.MissingSkill::name)
                .toList();
        result.put("missing_skills", missing);
        if (match.score() == null) {
            result.put("note", "Tin không ghi kỹ năng yêu cầu nên không chấm được điểm.");
        }
        return result;
    }

    @Override
    public Map<String, Object> compact(Map<String, Object> result) {
        Map<String, Object> compacted = new LinkedHashMap<>();
        compacted.put("job_id", result.get("job_id"));
        compacted.put("score", result.get("score"));
        compacted.put("missing_skills", result.get("missing_skills"));
        compacted.put("note", COMPACT_NOTE);
        return compacted;
    }
}
