package com.jobbeacon.dto.response;

import java.util.List;
import java.util.Map;

/**
 * @param jobs jobs of the turn's last search that found any, shown as cards under the reply
 */
public record ChatResponse(
        String reply,
        List<ToolCall> toolCalls,
        List<Map<String, Object>> jobs
) {
    public record ToolCall(String name, Map<String, Object> args, boolean success) {
    }
}
