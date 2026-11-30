package com.jobbeacon.llm.tool;

import com.google.genai.types.FunctionDeclaration;

import java.util.List;
import java.util.Map;

public interface LlmTool {

    String name();

    FunctionDeclaration declaration();

    Object execute(Map<String, Object> args);

    default Object execute(ToolContext context, Map<String, Object> args) {
        return execute(args);
    }

    default Map<String, Object> compact(Map<String, Object> result) {
        return LlmToolArgs.compactBySize(result);
    }

    /** Jobs of a successful result to show the user as cards, in the order the model sees them; none by default. */
    default List<Map<String, Object>> jobCards(Map<String, Object> result) {
        return List.of();
    }
}
