package com.jobbeacon.eval;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.genai.types.Candidate;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.google.genai.types.Tool;
import com.jobbeacon.client.GeminiChatClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stands in for {@link GeminiChatClient#streamWithTools} with an OpenAI-compatible chat-completions call, so the
 * production chat loop (prompt, tool declarations, history compaction, grounding) runs unchanged against other
 * models. Conversation, tools and the answer are converted between the Gemini types and the OpenAI format; tool calls
 * get positional ids since Gemini matches function responses by order. Settings follow the production chat config:
 * temperature 0.3, tool calling disabled with tool_choice=none when the loop asks for a final answer.
 */
final class OpenAiCompatChat {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Set<String> SCHEMA_KEYS = Set.of("type", "description", "enum", "items", "properties",
      "required", "minimum", "maximum", "minItems", "maxItems");
  private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

  /** Time spent waiting on provider rate limits; the eval subtracts it from turn latency. */
  static final AtomicLong WAITED_MS = new AtomicLong();

  private OpenAiCompatChat() {
  }

  static GeminiChatClient mockClient(String baseUrl, String apiKey, String model) {
    GeminiChatClient client = mock(GeminiChatClient.class);
    when(client.streamWithTools(anyString(), anyList(), anyList(), anyBoolean(), any())).thenAnswer(invocation -> {
      GenerateContentResponse response;
      try {
        response = call(baseUrl, apiKey, model, invocation.getArgument(0),
            invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3));
      } catch (RuntimeException exception) {
        throw exception;
      } catch (Exception exception) {
        throw new IllegalStateException(exception);
      }
      GeminiChatClient.ChatStream stream = mock(GeminiChatClient.ChatStream.class);
      Iterator<GenerateContentResponse> chunks = List.of(response).iterator();
      when(stream.iterator()).thenReturn(chunks);
      return stream;
    });
    return client;
  }

  static GenerateContentResponse call(String baseUrl, String apiKey, String model, String systemPrompt,
                                      List<Content> contents, List<Tool> tools, boolean allowTools) throws Exception {
    ObjectNode body = JSON.createObjectNode();
    body.put("model", model);
    body.put("temperature", 0.3);
    body.put("max_tokens", 4096);
    if (model.startsWith("openai/gpt-oss")) {
      body.put("reasoning_effort", "low");
    }
    body.set("messages", messages(systemPrompt, contents));
    ArrayNode toolArray = body.putArray("tools");
    for (Tool tool : tools) {
      for (FunctionDeclaration declaration : tool.functionDeclarations().orElse(List.of())) {
        ObjectNode function = toolArray.addObject().put("type", "function").putObject("function");
        function.put("name", declaration.name().orElseThrow());
        declaration.description().ifPresent(description -> function.put("description", description));
        function.set("parameters", declaration.parameters()
            .map(schema -> schema(readTree(schema.toJson())))
            .orElseGet(() -> JSON.createObjectNode().put("type", "object")));
      }
    }
    body.put("tool_choice", allowTools ? "auto" : "none");

    JsonNode answer = post(baseUrl, apiKey, body);
    JsonNode message = answer.path("choices").path(0).path("message");
    List<Part> parts = new ArrayList<>();
    String text = message.path("content").asText("");
    if (!text.isBlank()) {
      parts.add(Part.fromText(text));
    }
    for (JsonNode toolCall : message.path("tool_calls")) {
      JsonNode function = toolCall.path("function");
      String arguments = function.path("arguments").asText("{}");
      Map<String, Object> args = arguments.isBlank() ? Map.of() : JSON.readValue(arguments, Map.class);
      parts.add(Part.builder().functionCall(FunctionCall.builder()
          .name(function.path("name").asText()).args(args).build()).build());
    }
    JsonNode usage = answer.path("usage");
    return GenerateContentResponse.builder()
        .modelVersion(model)
        .usageMetadata(GenerateContentResponseUsageMetadata.builder()
            .promptTokenCount(usage.path("prompt_tokens").asInt())
            .candidatesTokenCount(usage.path("completion_tokens").asInt())
            .totalTokenCount(usage.path("total_tokens").asInt())
            .build())
        .candidates(List.of(Candidate.builder()
            .content(Content.builder().role("model").parts(parts).build())
            .build()))
        .build();
  }

  private static ArrayNode messages(String systemPrompt, List<Content> contents) {
    ArrayNode messages = JSON.createArrayNode();
    messages.addObject().put("role", "system").put("content", systemPrompt);
    Deque<String> pendingIds = new ArrayDeque<>();
    int callCounter = 0;
    for (Content content : contents) {
      String role = content.role().orElse("user");
      List<Part> parts = content.parts().orElse(List.of());
      StringBuilder text = new StringBuilder();
      ArrayNode toolCalls = JSON.createArrayNode();
      List<ObjectNode> toolResults = new ArrayList<>();
      for (Part part : parts) {
        if (part.thought().orElse(false)) {
          continue;
        }
        part.text().ifPresent(text::append);
        if (part.functionCall().isPresent()) {
          FunctionCall call = part.functionCall().get();
          String id = "call_" + (++callCounter);
          pendingIds.addLast(id);
          ObjectNode toolCall = toolCalls.addObject().put("id", id).put("type", "function");
          toolCall.putObject("function").put("name", call.name().orElse(""))
              .put("arguments", write(call.args().orElse(Map.of())));
        }
        if (part.functionResponse().isPresent()) {
          String id = pendingIds.isEmpty() ? "call_orphan" : pendingIds.removeFirst();
          ObjectNode result = JSON.createObjectNode().put("role", "tool").put("tool_call_id", id)
              .put("content", write(part.functionResponse().get().response().orElse(Map.of())));
          toolResults.add(result);
        }
      }
      if ("model".equals(role)) {
        ObjectNode message = messages.addObject().put("role", "assistant");
        if (!text.isEmpty()) {
          message.put("content", text.toString());
        } else {
          message.putNull("content");
        }
        if (!toolCalls.isEmpty()) {
          message.set("tool_calls", toolCalls);
        }
      } else {
        toolResults.forEach(messages::add);
        if (!text.isEmpty()) {
          messages.addObject().put("role", "user").put("content", text.toString());
        }
      }
    }
    return messages;
  }

  /** Gemini schema JSON (upper-case types, nullable) to JSON Schema. */
  private static JsonNode schema(JsonNode gemini) {
    ObjectNode out = JSON.createObjectNode();
    gemini.fields().forEachRemaining(entry -> {
      String key = entry.getKey();
      JsonNode value = entry.getValue();
      if (!SCHEMA_KEYS.contains(key)) {
        return;
      }
      switch (key) {
        case "type" -> out.put("type", value.asText().toLowerCase());
        case "items" -> out.set("items", schema(value));
        case "properties" -> {
          ObjectNode properties = out.putObject("properties");
          value.fields().forEachRemaining(property -> properties.set(property.getKey(), schema(property.getValue())));
        }
        default -> out.set(key, value);
      }
    });
    return out;
  }

  private static JsonNode post(String baseUrl, String apiKey, ObjectNode body) throws Exception {
    String payload = JSON.writeValueAsString(body);
    Exception last = null;
    for (int attempt = 0; attempt < 15; attempt++) {
      HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
          .timeout(Duration.ofSeconds(120))
          .header("Content-Type", "application/json")
          .header("Authorization", "Bearer " + apiKey)
          .POST(HttpRequest.BodyPublishers.ofString(payload))
          .build();
      HttpResponse<String> response;
      try {
        response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
      } catch (Exception exception) {
        last = exception;
        Thread.sleep(5000);
        WAITED_MS.addAndGet(5000);
        continue;
      }
      if (response.statusCode() == 200) {
        JsonNode answer = JSON.readTree(response.body());
        if (answer.has("error")) {
          last = new IllegalStateException(answer.path("error").toString());
          Thread.sleep(5000);
          continue;
        }
        return answer;
      }
      String error = response.body().length() > 300 ? response.body().substring(0, 300) : response.body();
      System.out.println("  compat retry " + attempt + " " + response.statusCode() + " " + error.replace('\n', ' '));
      if (response.statusCode() == 429 || response.statusCode() >= 500) {
        long waitSeconds = response.headers().firstValue("retry-after").map(Double::parseDouble)
            .map(seconds -> (long) Math.ceil(seconds) + 1).orElse(20L);
        Thread.sleep(Math.min(90, waitSeconds) * 1000);
        WAITED_MS.addAndGet(Math.min(90, waitSeconds) * 1000);
        last = new IllegalStateException(response.statusCode() + " " + error);
        continue;
      }
      throw new IllegalStateException(response.statusCode() + " " + error);
    }
    throw new IllegalStateException("compat call failed", last);
  }

  private static JsonNode readTree(String json) {
    try {
      return JSON.readTree(json);
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private static String write(Object value) {
    try {
      return JSON.writeValueAsString(value);
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }
}
