package com.jobbeacon.service.impl;

import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.GenerateContentResponsePromptFeedback;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.google.genai.types.Tool;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobbeacon.client.GeminiChatClient;
import com.jobbeacon.configuration.ChatStreamConfiguration.ChatStreamExecutor;
import com.jobbeacon.dto.request.ChatRequest;
import com.jobbeacon.dto.response.ChatResponse;
import com.jobbeacon.dto.response.ResponseGeneral;
import com.jobbeacon.exception.ChatException;
import com.jobbeacon.exception.GeminiEmptyResponseException;
import com.jobbeacon.llm.ChatHistoryCompactor;
import com.jobbeacon.llm.ChatQuota;
import com.jobbeacon.llm.ChatReplyGrounding;
import com.jobbeacon.llm.ChatSessionLock;
import com.jobbeacon.llm.ChatSessionStore;
import com.jobbeacon.llm.ChatStreamAggregator;
import com.jobbeacon.llm.ChatTurnLog;
import com.jobbeacon.llm.ChatTurnRecorder;
import com.jobbeacon.llm.ChatTurnListener;
import com.jobbeacon.llm.ChatTurnListener.ChatTurnCancelledException;
import com.jobbeacon.llm.ChatbotPrompt;
import com.jobbeacon.llm.SseChatTurnListener;
import com.jobbeacon.llm.tool.LlmToolRegistry;
import com.jobbeacon.llm.tool.ToolContext;
import com.jobbeacon.service.ChatbotService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

@Slf4j
@Service
public class ChatbotServiceImpl implements ChatbotService {

    private static final int MAX_TOOL_ROUNDS = 5;

    private static final int MAX_ROUND_ATTEMPTS = 2;

    private static final Duration LOCK_TTL_MARGIN = Duration.ofSeconds(15);

    private static final int HTTP_REQUEST_TIMEOUT = 408;

    private static final int HTTP_TOO_MANY_REQUESTS = 429;

    private static final int HTTP_SERVER_ERROR = 500;

    private static final String ROUND_SEPARATOR = "\n\n";

    private static final String FALLBACK_REPLY =
            "Xin lỗi, mình chưa xử lý được yêu cầu này. Bạn thử diễn đạt lại giúp mình nhé.";

    private final GeminiChatClient geminiChatClient;
    private final LlmToolRegistry toolRegistry;
    private final ChatSessionStore sessionStore;
    private final ChatSessionLock sessionLock;
    private final ChatHistoryCompactor compactor;
    private final ChatTurnRecorder turnRecorder;
    private final ChatQuota quota;
    private final ChatStreamExecutor streamExecutor;
    private final ObjectMapper objectMapper;
    private final MessageSource messageSource;
    private final Duration turnDeadline;
    private final Duration sseTimeout;

    public ChatbotServiceImpl(
            GeminiChatClient geminiChatClient,
            LlmToolRegistry toolRegistry,
            ChatSessionStore sessionStore,
            ChatSessionLock sessionLock,
            ChatHistoryCompactor compactor,
            ChatTurnRecorder turnRecorder,
            ChatQuota quota,
            ChatStreamExecutor streamExecutor,
            ObjectMapper objectMapper,
            MessageSource messageSource,
            @Value("${app.chat.turn-deadline:45s}") Duration turnDeadline,
            @Value("${app.chat.stream.sse-timeout:60s}") Duration sseTimeout
    ) {
        this.geminiChatClient = geminiChatClient;
        this.toolRegistry = toolRegistry;
        this.sessionStore = sessionStore;
        this.sessionLock = sessionLock;
        this.compactor = compactor;
        this.turnRecorder = turnRecorder;
        this.quota = quota;
        this.streamExecutor = streamExecutor;
        this.objectMapper = objectMapper;
        this.messageSource = messageSource;
        this.turnDeadline = turnDeadline;
        this.sseTimeout = sseTimeout;
    }

    @Override
    public ResponseGeneral<ChatResponse> chat(UUID userId, ChatRequest request) {
        consumeQuota(userId);
        // The reply is returned whole, after grounding, so the streamed text is not needed.
        ChatResponse result = runTurn(userId, request.message(), new ChatTurnListener() {
        });
        return ResponseGeneral.ofSuccess("success", result);
    }

    @Override
    public ChatResponse runTurn(UUID userId, String message, ChatTurnListener listener) {
        Turn turn = new Turn(userId, listener);
        String lockToken = acquireLock(turn);
        try {
            ChatResponse response = runLocked(turn, message);
            turn.outcome = turn.discarded ? Outcome.DISCARDED : turn.fallback ? Outcome.FALLBACK : Outcome.OK;
            return response;
        } catch (ChatTurnCancelledException exception) {
            turn.outcome = Outcome.CANCELLED;
            throw exception;
        } catch (ChatException exception) {
            turn.outcome = Outcome.ERROR;
            throw exception;
        } catch (RuntimeException exception) {
            if (listener.isCancelled()) {
                turn.outcome = Outcome.CANCELLED;
                throw new ChatTurnCancelledException();
            }
            turn.outcome = Outcome.ERROR;
            throw unavailable(turn, "turn", exception);
        } finally {
            sessionLock.release(userId, lockToken);
            logMetrics(turn);
        }
    }

    @Override
    public SseEmitter stream(UUID userId, String message, Locale locale) {
        consumeQuota(userId);
        String errorMessage = messageSource.getMessage(ChatException.UNAVAILABLE, null, ChatException.UNAVAILABLE,
                locale);
        SseEmitter emitter = new SseEmitter(sseTimeout.toMillis());
        SseChatTurnListener listener = new SseChatTurnListener(emitter, objectMapper);
        try {
            streamExecutor.submit(() -> runStreamTurn(userId, message, listener, errorMessage));
        } catch (RejectedExecutionException exception) {
            log.error("(stream) Chat stream executor rejected the turn: userId={}", userId, exception);
            listener.error(errorMessage);
        }
        return emitter;
    }

    private void runStreamTurn(UUID userId, String message, SseChatTurnListener listener, String errorMessage) {
        try {
            listener.done(runTurn(userId, message, listener));
        } catch (ChatTurnCancelledException exception) {
            listener.complete();
        } catch (ChatException exception) {
            listener.error(errorMessage);
        } catch (RuntimeException exception) {
            log.error("(runStreamTurn) Chat stream failed: userId={}, error={}",
                    userId, exception.getClass().getSimpleName(), exception);
            listener.error(errorMessage);
        }
    }

    /** Rejects the message, before any Gemini call, when the user has used today's messages. */
    private void consumeQuota(UUID userId) {
        if (quota.tryConsume(userId)) {
            return;
        }
        log.info("(consumeQuota) Chat daily limit reached: userId={}", userId);
        turnRecorder.record(new ChatTurnLog(UUID.randomUUID(), userId, Instant.now(), null, Outcome.LIMITED.label,
                0, 0, 0, 0, 0, List.of()));
        throw ChatException.dailyLimit();
    }

    @Override
    public void clearSession(UUID userId) {
        sessionStore.delete(userId);
    }

    private String acquireLock(Turn turn) {
        Optional<String> token;
        try {
            token = sessionLock.tryAcquire(turn.userId, turnDeadline.plus(LOCK_TTL_MARGIN));
        } catch (RuntimeException exception) {
            turn.outcome = Outcome.ERROR;
            logMetrics(turn);
            throw unavailable(turn, "lock", exception);
        }
        if (token.isEmpty()) {
            turn.outcome = Outcome.BUSY;
            logMetrics(turn);
            throw ChatException.busy();
        }
        return token.get();
    }

    private ChatResponse runLocked(Turn turn, String message) {
        Instant deadline = Instant.now().plus(turnDeadline);
        String generation = readGeneration(turn);
        List<Content> contents = loadSession(turn);
        int turnStartIndex = contents.size();
        contents.add(Content.builder().role("user").parts(Part.fromText(message)).build());

        String systemPrompt = ChatbotPrompt.systemPrompt();
        List<Tool> tools = List.of(toolRegistry.tool());
        List<ChatResponse.ToolCall> toolCalls = new ArrayList<>();
        for (int round = 0; ; round++) {
            boolean allowTools = round < MAX_TOOL_ROUNDS;
            ChatStreamAggregator aggregator = streamRound(turn, systemPrompt, contents, tools, allowTools, deadline);
            List<FunctionCall> calls = aggregator.functionCalls();
            if (calls.isEmpty() || !allowTools) {
                contents.add(finalContent(turn, aggregator, calls));
                break;
            }

            aggregator.content().ifPresent(contents::add);
            List<Part> results = new ArrayList<>();
            for (FunctionCall call : calls) {
                checkCancelled(turn);
                String name = call.name().orElse("");
                Map<String, Object> args = call.args().orElse(Map.of());
                turn.listener.onToolCall(name, args);
                turn.tools.add(name);
                Map<String, Object> result = toolRegistry.run(new ToolContext(turn.userId), name, args);
                toolCalls.add(new ChatResponse.ToolCall(name, args, !result.containsKey("error")));
                turn.toolLogs.add(toolCallLog(name, args, result));
                List<Map<String, Object>> cards = toolRegistry.jobCards(name, result);
                if (!cards.isEmpty()) {
                    turn.jobs = cards;
                    turn.listener.onJobs(cards);
                }
                results.add(Part.fromFunctionResponse(name, result));
            }
            contents.add(Content.builder().role("user").parts(results).build());
        }

        checkCancelled(turn);
        String reply = ground(turn, contents, turnStartIndex);
        List<Content> compacted = compactor.compact(contents, turnStartIndex);
        OptionalInt saved;
        try {
            saved = sessionStore.save(turn.userId, generation, compacted);
        } catch (RuntimeException exception) {
            throw unavailable(turn, "save", exception);
        }
        if (saved.isPresent()) {
            turn.historyTokensEst = saved.getAsInt();
        } else {
            turn.discarded = true;
            log.info("(runLocked) Chat session was cleared during the turn, history not saved: userId={}",
                    turn.userId);
        }
        return new ChatResponse(reply, toolCalls, turn.jobs);
    }

    /**
     * Takes out of the turn's model text every link {@link ChatReplyGrounding} does not allow, in the stored
     * history too, and returns the grounded reply. The text already streamed is replaced on the client by the
     * reply of the {@code done} event.
     */
    private String ground(Turn turn, List<Content> contents, int turnStartIndex) {
        Set<String> knownIds = ChatReplyGrounding.knownIds(contents);
        ChatReplyGrounding.Result reply = ChatReplyGrounding.ground(turn.reply.toString().trim(), knownIds);
        if (!reply.changed()) {
            return reply.text();
        }
        turn.ungroundedLinks = reply.removedLinks();
        log.warn("(ground) Removed links not backed by tool results: userId={}, links={}",
                turn.userId, reply.removedLinks());
        for (int i = Math.max(0, turnStartIndex); i < contents.size(); i++) {
            Content content = contents.get(i);
            if ("model".equals(content.role().orElse(null))) {
                contents.set(i, groundContent(content, knownIds));
            }
        }
        return reply.text();
    }

    private static Content groundContent(Content content, Set<String> knownIds) {
        List<Part> parts = content.parts().orElse(List.of());
        List<Part> grounded = new ArrayList<>(parts.size());
        boolean changed = false;
        for (Part part : parts) {
            String text = part.text().orElse(null);
            if (text == null || part.thought().orElse(false)) {
                grounded.add(part);
                continue;
            }
            ChatReplyGrounding.Result result = ChatReplyGrounding.ground(text, knownIds);
            changed |= result.changed();
            grounded.add(result.changed() ? part.toBuilder().text(result.text()).build() : part);
        }
        return changed ? content.toBuilder().parts(grounded).build() : content;
    }

    private String readGeneration(Turn turn) {
        try {
            return sessionStore.generation(turn.userId);
        } catch (RuntimeException exception) {
            throw unavailable(turn, "load", exception);
        }
    }

    private List<Content> loadSession(Turn turn) {
        try {
            return sessionStore.load(turn.userId);
        } catch (RuntimeException exception) {
            throw unavailable(turn, "load", exception);
        }
    }

    /**
     * Streams one round. A round that failed mid-stream before any text reached the listener is retried once
     * with a fresh aggregator; once text was emitted the turn fails.
     */
    private ChatStreamAggregator streamRound(Turn turn, String systemPrompt, List<Content> contents,
                                             List<Tool> tools, boolean allowTools, Instant deadline) {
        for (int attempt = 1; ; attempt++) {
            checkCancelled(turn);
            checkDeadline(turn, deadline);
            if (attempt == 1) {
                turn.rounds++;
            }
            ChatStreamAggregator aggregator = new ChatStreamAggregator(turn::emit);
            turn.roundStarted();

            GeminiChatClient.ChatStream stream;
            try {
                stream = geminiChatClient.streamWithTools(systemPrompt, contents, tools, allowTools, deadline);
            } catch (GeminiEmptyResponseException exception) {
                log.warn("(streamRound) Gemini returned an empty stream: userId={}, round={}",
                        turn.userId, turn.rounds);
                return aggregator;
            } catch (RuntimeException exception) {
                throw unavailable(turn, "open", exception);
            }

            try (stream) {
                for (GenerateContentResponse chunk : stream) {
                    aggregator.accept(chunk);
                    checkCancelled(turn);
                }
                turn.addUsage(aggregator.usageMetadata());
                aggregator.modelVersion().ifPresent(model -> turn.model = model);
                return aggregator;
            } catch (ChatTurnCancelledException exception) {
                throw exception;
            } catch (RuntimeException exception) {
                checkCancelled(turn);
                if (isRetryableMidStream(exception) && !aggregator.hasEmittedText() && attempt < MAX_ROUND_ATTEMPTS) {
                    log.warn("(streamRound) Gemini stream failed before any text, retry round: userId={}, "
                                    + "round={}, error={}", turn.userId, turn.rounds, describe(exception));
                    continue;
                }
                throw unavailable(turn, "stream", exception);
            }
        }
    }

    private boolean isRetryableMidStream(RuntimeException exception) {
        if (exception instanceof GenAiIOException) {
            return true;
        }
        if (exception instanceof ApiException apiException) {
            int code = apiException.code();
            return code == HTTP_TOO_MANY_REQUESTS || code == HTTP_REQUEST_TIMEOUT || code >= HTTP_SERVER_ERROR;
        }
        return false;
    }

    /**
     * Model content stored for the last round. Function calls in a forced text round have no response,
     * so only the text is kept. An empty or blocked answer always ends with {@link #FALLBACK_REPLY}
     * (after any text of earlier rounds), so the stored history and the streamed text stay the same.
     */
    private Content finalContent(Turn turn, ChatStreamAggregator aggregator, List<FunctionCall> calls) {
        String text = aggregator.text().trim();
        if (!calls.isEmpty()) {
            log.warn("(finalContent) Gemini returned function calls in the final round: userId={}, calls={}",
                    turn.userId, calls.size());
        }
        if (!text.isEmpty()) {
            return calls.isEmpty()
                    ? aggregator.content().orElseGet(() -> textContent(text))
                    : textContent(text);
        }

        log.warn("(finalContent) Gemini returned no text: userId={}, finishReason={}, blockReason={}",
                turn.userId,
                aggregator.finishReason().orElse(null),
                aggregator.promptFeedback().flatMap(GenerateContentResponsePromptFeedback::blockReason).orElse(null));
        turn.fallback = true;
        turn.emit(FALLBACK_REPLY);
        return textContent(FALLBACK_REPLY);
    }

    private Content textContent(String text) {
        return Content.builder().role("model").parts(Part.fromText(text)).build();
    }

    private void checkCancelled(Turn turn) {
        if (turn.listener.isCancelled()) {
            throw new ChatTurnCancelledException();
        }
    }

    private void checkDeadline(Turn turn, Instant deadline) {
        if (!Instant.now().isBefore(deadline)) {
            log.error("(checkDeadline) Chat turn exceeded deadline: userId={}, round={}, deadline={}",
                    turn.userId, turn.rounds, turnDeadline);
            throw ChatException.unavailable();
        }
    }

    private ChatException unavailable(Turn turn, String stage, RuntimeException exception) {
        log.error("(runTurn) Chat turn failed: userId={}, stage={}, round={}, error={}",
                turn.userId, stage, turn.rounds, describe(exception), exception);
        return ChatException.unavailable(exception);
    }

    private String describe(RuntimeException exception) {
        if (exception instanceof ApiException apiException) {
            return "ApiException(code=%d, status=%s)".formatted(apiException.code(), apiException.status());
        }
        return exception.getClass().getSimpleName();
    }

    private void logMetrics(Turn turn) {
        long latencyMs = Duration.ofNanos(System.nanoTime() - turn.startNanos).toMillis();
        log.info("(runTurn) Chat turn metrics: userId={}, outcome={}, model={}, rounds={}, tools={}, "
                        + "promptTokens={}, outputTokens={}, historyTokensEst={}, ungroundedLinks={}, latencyMs={}",
                turn.userId, turn.outcome.label, turn.model, turn.rounds, turn.tools, turn.promptTokens,
                turn.outputTokens, turn.historyTokensEst, turn.ungroundedLinks, latencyMs);
        turnRecorder.record(new ChatTurnLog(UUID.randomUUID(), turn.userId, turn.startedAt, turn.model,
                turn.outcome.label, turn.rounds, turn.promptTokens, turn.outputTokens, latencyMs,
                turn.ungroundedLinks, turn.toolLogs));
    }

    /** What is stored of one tool call: the arguments, and for search_jobs how many jobs matched. */
    private static ChatTurnLog.ToolCallLog toolCallLog(String name, Map<String, Object> args,
                                                       Map<String, Object> result) {
        Object error = result.get("error");
        Integer resultCount = null;
        if (result.get("result") instanceof Map<?, ?> body && body.get("total") instanceof Number total) {
            resultCount = (int) Math.min(Integer.MAX_VALUE, total.longValue());
        }
        return new ChatTurnLog.ToolCallLog(name, args, error == null, resultCount,
                error == null ? null : error.toString());
    }

    private enum Outcome {
        OK("ok"), FALLBACK("fallback"), ERROR("error"), CANCELLED("cancelled"), BUSY("busy"),
        DISCARDED("discarded"), LIMITED("limited");

        private final String label;

        Outcome(String label) {
            this.label = label;
        }
    }

    /** Mutable state of one turn; used by a single thread. */
    private static final class Turn {

        private final UUID userId;
        private final ChatTurnListener listener;
        private final long startNanos = System.nanoTime();
        private final Instant startedAt = Instant.now();
        private final List<ChatTurnLog.ToolCallLog> toolLogs = new ArrayList<>();
        private String model;
        private int ungroundedLinks;
        private List<Map<String, Object>> jobs = List.of();
        private final StringBuilder reply = new StringBuilder();
        private final List<String> tools = new ArrayList<>();
        private boolean roundHasText;
        private boolean fallback;
        private boolean discarded;
        private int rounds;
        private long promptTokens;
        private long outputTokens;
        private Integer historyTokensEst;
        private Outcome outcome = Outcome.ERROR;

        private Turn(UUID userId, ChatTurnListener listener) {
            this.userId = userId;
            this.listener = listener;
        }

        private void roundStarted() {
            roundHasText = false;
        }

        /** Sends text to the listener, separating text of a new round from text of earlier rounds. */
        private void emit(String text) {
            if (!roundHasText && !reply.isEmpty()) {
                reply.append(ROUND_SEPARATOR);
                listener.onDelta(ROUND_SEPARATOR);
            }
            roundHasText = true;
            reply.append(text);
            listener.onDelta(text);
        }

        private void addUsage(Optional<GenerateContentResponseUsageMetadata> usage) {
            usage.ifPresent(metadata -> {
                promptTokens += metadata.promptTokenCount().orElse(0);
                outputTokens += metadata.candidatesTokenCount().orElse(0)
                        + metadata.thoughtsTokenCount().orElse(0);
            });
        }
    }
}
