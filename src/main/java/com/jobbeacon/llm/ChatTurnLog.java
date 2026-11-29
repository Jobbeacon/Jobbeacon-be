package com.jobbeacon.llm;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * How one chatbot turn ran, stored for admin statistics. Holds no message or reply text.
 *
 * @param ungroundedLinks links taken out of the reply by {@link ChatReplyGrounding}
 */
public record ChatTurnLog(
        UUID id,
        UUID userId,
        Instant createdAt,
        String model,
        String outcome,
        int rounds,
        long promptTokens,
        long outputTokens,
        long latencyMs,
        int ungroundedLinks,
        List<ToolCallLog> toolCalls
) {

    public ChatTurnLog {
        toolCalls = List.copyOf(toolCalls);
    }

    /**
     * @param resultCount total matching jobs of a {@code search_jobs} call, else null
     * @param errorCode   error the tool returned to the model, null on success
     */
    public record ToolCallLog(
            String toolName,
            Map<String, Object> args,
            boolean success,
            Integer resultCount,
            String errorCode
    ) {
    }
}
