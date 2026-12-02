package io.github.simmonsep.smartlink.ai;

import io.github.simmonsep.smartlink.exception.InvalidRequestException;
import io.github.simmonsep.smartlink.exception.UrlNotFoundException;
import io.github.simmonsep.smartlink.observability.LinkMetrics;
import io.github.simmonsep.smartlink.service.AnalyticsService;
import io.github.simmonsep.smartlink.stats.AnomalyDetector;
import io.github.simmonsep.smartlink.stats.AnomalyResult;
import io.github.simmonsep.smartlink.stats.Granularity;
import io.github.simmonsep.smartlink.stats.TrafficWindow;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import io.micrometer.context.ContextSnapshot;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Turns a question plus a fixed window into a report.
 *
 * <p>Facts first, model second: the server computes the statistics and the anomaly verdict, renders the
 * numbers into {@code facts}, and hands the model only evidence ids. The model writes prose and cites ids;
 * anything it cites that the server did not produce invalidates the answer while the facts are kept. Model
 * calls are bounded by a concurrency limit and a total timeout so an analysis request cannot occupy the
 * request pool indefinitely.</p>
 */
@Service
public class AnalysisService {

    private static final Logger log = LoggerFactory.getLogger(AnalysisService.class);

    public static final String SUCCESS = "SUCCESS";
    public static final String INSUFFICIENT_DATA = "INSUFFICIENT_DATA";
    public static final String MODEL_UNAVAILABLE = "MODEL_UNAVAILABLE";
    public static final String MODEL_TIMEOUT = "MODEL_TIMEOUT";
    public static final String INVALID_MODEL_OUTPUT = "INVALID_MODEL_OUTPUT";

    private static final int MAX_TOOL_ROUNDS = 4;

    private final AnalyticsService analyticsService;
    private final AnomalyDetector anomalyDetector;
    private final AiGateway gateway;
    private final ObservationRegistry observationRegistry;
    private final LinkMetrics linkMetrics;
    private final tools.jackson.databind.json.JsonMapper jsonMapper;
    private final ToolCallingManager toolCallingManager = ToolCallingManager.builder().build();
    private final Duration timeout;
    private final Semaphore permits;
    private final ExecutorService executor;

    public AnalysisService(
        AnalyticsService analyticsService,
        AnomalyDetector anomalyDetector,
        AiGateway gateway,
        ObservationRegistry observationRegistry,
        LinkMetrics linkMetrics,
        tools.jackson.databind.json.JsonMapper jsonMapper,
        @Value("${app.ai.timeout}") Duration timeout,
        @Value("${app.ai.max-concurrency}") int maxConcurrency
    ) {
        this.analyticsService = analyticsService;
        this.anomalyDetector = anomalyDetector;
        this.gateway = gateway;
        this.observationRegistry = observationRegistry;
        this.linkMetrics = linkMetrics;
        this.jsonMapper = jsonMapper;
        this.timeout = timeout;

        int concurrency = Math.max(1, maxConcurrency);
        this.permits = new Semaphore(concurrency);
        AtomicInteger counter = new AtomicInteger();
        this.executor = Executors.newFixedThreadPool(concurrency, runnable -> {
            Thread thread = new Thread(runnable, "ai-analysis-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    public AnalysisReport analyse(String shortCode, Long callerId, Instant from, Instant to, String question) {
        if (question == null || question.isBlank()) {
            throw new InvalidRequestException("question is required");
        }

        TrafficWindow window = analyticsService.window(shortCode, callerId, from, to, Granularity.HOUR);
        AnomalyResult anomaly = anomalyDetector.detect(shortCode, callerId, window.from(), window.to());

        List<EvidenceItem> evidence = buildEvidence(window, anomaly);
        Map<String, Object> facts = buildFacts(window, anomaly);
        AnalysisReport.Window reportWindow =
            new AnalysisReport.Window(shortCode, window.from(), window.to(), Granularity.HOUR.name());

        ChatModel model = gateway.model();
        if (model == null) {
            return failure(MODEL_UNAVAILABLE, "no model provider is configured", evidence, facts, reportWindow,
                new AnalysisReport.ModelInfo(gateway.provider(), gateway.modelId(), 0));
        }
        if (!acquirePermit()) {
            return failure(MODEL_UNAVAILABLE, "analysis concurrency limit reached", evidence, facts, reportWindow,
                new AnalysisReport.ModelInfo(gateway.provider(), gateway.modelId(), 0));
        }

        long started = System.nanoTime();
        ModelDraft draft;
        try {
            AnalysisToolbox toolbox = new AnalysisToolbox(
                analyticsService, anomalyDetector, linkMetrics, shortCode, callerId, window.from(), window.to());
            draft = Observation.createNotStarted("ai.model.call", observationRegistry)
                .lowCardinalityKeyValue("ai.provider", gateway.provider())
                .observe(() -> callModelUnchecked(model, buildPrompt(shortCode, window, evidence, question),
                    toolbox));
        } catch (RuntimeException ex) {
            Throwable cause = deepest(ex);
            if (cause instanceof ModelOutputException) {
                log.warn("model output rejected: {}", cause.getMessage());
                return failure(INVALID_MODEL_OUTPUT, cause.getMessage(), evidence, facts, reportWindow,
                    new AnalysisReport.ModelInfo(gateway.provider(), gateway.modelId(), elapsedMs(started)));
            }
            if (cause instanceof TimeoutException) {
                return failure(MODEL_TIMEOUT, "model did not answer within " + timeout.toMillis() + " ms",
                    evidence, facts, reportWindow,
                    new AnalysisReport.ModelInfo(gateway.provider(), gateway.modelId(), elapsedMs(started)));
            }
            log.warn("model call failed: {}", cause.toString());
            return failure(MODEL_UNAVAILABLE, "model provider call failed: " + cause.getClass().getSimpleName(),
                evidence, facts, reportWindow,
                new AnalysisReport.ModelInfo(gateway.provider(), gateway.modelId(), elapsedMs(started)));
        } finally {
            permits.release();
        }

        AnalysisReport.ModelInfo modelInfo =
            new AnalysisReport.ModelInfo(gateway.provider(), gateway.modelId(), elapsedMs(started));

        String invalid = validate(draft, evidence);
        if (invalid != null) {
            return failure(INVALID_MODEL_OUTPUT, invalid, evidence, facts, reportWindow, modelInfo);
        }

        String status = (AnomalyResult.INSUFFICIENT_DATA.equals(anomaly.status()) || window.pv() == 0)
            ? INSUFFICIENT_DATA : SUCCESS;

        List<AnalysisReport.Finding> findings = draft.findings() == null ? List.of()
            : draft.findings().stream()
                .map(finding -> new AnalysisReport.Finding(finding.text(),
                    finding.evidenceIds() == null ? List.of() : List.copyOf(finding.evidenceIds())))
                .toList();

        List<String> limitations = new ArrayList<>(
            draft.limitations() == null ? List.of() : draft.limitations());
        limitations.add("findings 与 summary 是模型表述；数值与结论以 facts 和 evidence 为准");
        limitations.add(TrafficWindow.DEFINITION);
        if (!window.integrity().known() || window.integrity().lag() > 0) {
            limitations.add(window.integrity().note());
        }
        if (AnomalyResult.INSUFFICIENT_DATA.equals(anomaly.status())) {
            limitations.add(anomaly.note());
        }

        return new AnalysisReport(status, draft.summary(), findings, evidence, limitations, facts,
            modelInfo, reportWindow);
    }

    /**
     * Runs one analysis call: the model may request the read-only tools, Spring AI executes them against the
     * session-bound toolbox, and the loop stops when the model answers or the round guard trips.
     *
     * <p>Spring AI 2.0 moves tool execution into an advisor that is only registered for auto-configured
     * {@code ChatClient} beans; a manually built client returns the raw tool call with empty content. The loop
     * is therefore driven explicitly with {@link ToolCallingManager}, which is the same component the advisor
     * uses, so the tool registration, argument binding and result conversion are unchanged.</p>
     */
    /**
     * Observation callbacks are unchecked; this adapter keeps the checked timeout handling in one place and
     * preserves the cause so the caller can still distinguish a timeout from a provider failure.
     */
    private ModelDraft callModelUnchecked(ChatModel model, String userPrompt, AnalysisToolbox toolbox) {
        try {
            return callModel(model, userPrompt, toolbox);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ModelCallException(ex);
        }
    }

    private static Throwable deepest(Throwable throwable) {
        Throwable current = throwable;
        while (current != null && current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static final class ModelCallException extends RuntimeException {
        private ModelCallException(Throwable cause) {
            super(cause);
        }
    }

    private ModelDraft callModel(ChatModel model, String userPrompt, AnalysisToolbox toolbox) throws Exception {
        // The model call (and every tool it triggers) runs on a worker thread: carry the request trace
        // context over so the tool queries show up inside the analysis trace.
        ContextSnapshot snapshot = ContextSnapshot.captureAll();
        var future = executor.submit(() -> snapshot.wrap(() -> {
            ToolCallback[] callbacks = MethodToolCallbackProvider.builder()
                .toolObjects(toolbox)
                .build()
                .getToolCallbacks();

            List<Message> messages = new ArrayList<>();
            messages.add(new SystemMessage(AiGateway.SYSTEM_PROMPT));
            messages.add(new UserMessage(userPrompt));

            // Provider models cast the options to their own type (DeepSeekChatModel does
            // `(DeepSeekChatOptions) prompt.getOptions()`), so the tool callbacks are added by mutating the
            // model's own default options instead of building a generic ToolCallingChatOptions.
            ChatOptions defaults = model.getDefaultOptions();
            ChatOptions options = defaults instanceof ToolCallingChatOptions toolDefaults
                ? toolDefaults.mutate().toolCallbacks(List.of(callbacks)).build()
                : ToolCallingChatOptions.builder().toolCallbacks(List.of(callbacks)).build();
            Prompt prompt = new Prompt(messages, options);

            ChatResponse response = model.call(prompt);
            int rounds = 0;
            while (response.hasToolCalls() && rounds++ < MAX_TOOL_ROUNDS) {
                ToolExecutionResult result = toolCallingManager.executeToolCalls(prompt, response);
                prompt = new Prompt(result.conversationHistory(), prompt.getOptions());
                response = model.call(prompt);
            }

            String content = response.getResult() == null ? null : response.getResult().getOutput().getText();
            return parseDraft(content);
        }).call());
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw ex;
        }
    }

    private ModelDraft parseDraft(String content) {
        if (content == null || content.isBlank()) {
            throw new ModelOutputException("model returned no content");
        }
        String json = content.trim();
        int start = json.indexOf('{');
        int end = json.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new ModelOutputException("model reply is not a JSON object: "
                + content.substring(0, Math.min(120, content.length())));
        }
        try {
            return jsonMapper.readValue(json.substring(start, end + 1), ModelDraft.class);
        } catch (RuntimeException ex) {
            throw new ModelOutputException("model reply does not match the report schema: " + ex.getMessage());
        }
    }

    private static final class ModelOutputException extends RuntimeException {
        private ModelOutputException(String message) {
            super(message);
        }
    }

    private boolean acquirePermit() {
        try {
            return permits.tryAcquire(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * @return {@code null} when the draft is acceptable, otherwise the contract status reason
     */
    /**
     * Contract for anything the model produced: a summary, and findings that each carry text plus at least
     * one evidence id the server itself issued. A null list item, a blank finding or an unknown id
     * invalidates the narrative while the server-rendered facts are kept (see {@link #failure}).
     */
    private String validate(ModelDraft draft, List<EvidenceItem> evidence) {
        if (draft == null) {
            return "model returned no structured output";
        }
        if (draft.summary() == null || draft.summary().isBlank()) {
            return "model output has an empty summary";
        }

        Set<String> allowed = new HashSet<>();
        evidence.forEach(item -> allowed.add(item.id()));

        if (draft.findings() != null) {
            for (int index = 0; index < draft.findings().size(); index++) {
                ModelDraft.Finding finding = draft.findings().get(index);
                if (finding == null) {
                    return "model output contains a null finding at index " + index;
                }
                if (finding.text() == null || finding.text().isBlank()) {
                    return "finding " + index + " has no text";
                }
                if (finding.evidenceIds() == null || finding.evidenceIds().isEmpty()) {
                    return "finding " + index + " cites no evidence";
                }
                for (String id : finding.evidenceIds()) {
                    if (id == null || !allowed.contains(id)) {
                        return "finding " + index + " cites an invalid evidence id: " + id;
                    }
                }
            }
        }

        if (draft.evidenceIds() != null) {
            for (String id : draft.evidenceIds()) {
                if (id == null || !allowed.contains(id)) {
                    return "model cited an evidence id the server did not produce: " + id;
                }
            }
        }

        if (draft.limitations() != null) {
            for (int index = 0; index < draft.limitations().size(); index++) {
                String limitation = draft.limitations().get(index);
                if (limitation == null || limitation.isBlank()) {
                    return "limitations contain an empty entry at index " + index;
                }
            }
        }
        return null;
    }

    private AnalysisReport failure(String status, String reason, List<EvidenceItem> evidence,
                                   Map<String, Object> facts, AnalysisReport.Window window,
                                   AnalysisReport.ModelInfo modelInfo) {
        List<String> limitations = new ArrayList<>();
        limitations.add(reason);
        limitations.add("the facts and evidence below are server-rendered and do not depend on the model");
        limitations.add(TrafficWindow.DEFINITION);
        return new AnalysisReport(status, fallbackSummary(facts), List.of(), evidence, limitations, facts,
            modelInfo, window);
    }

    private String fallbackSummary(Map<String, Object> facts) {
        return "窗口 %s 至 %s 共 %s 次访问；基线窗口 %s 次；变化 %s。"
            .formatted(facts.get("from"), facts.get("to"), facts.get("pv"),
                facts.get("baselinePv"), facts.get("changeRatio"));
    }

    private List<EvidenceItem> buildEvidence(TrafficWindow window, AnomalyResult anomaly) {
        List<EvidenceItem> evidence = new ArrayList<>();

        Map<String, Object> windowData = new LinkedHashMap<>();
        windowData.put("shortCode", window.shortCode());
        windowData.put("from", window.from());
        windowData.put("to", window.to());
        windowData.put("granularity", window.granularity());
        windowData.put("totalPv", window.pv());
        windowData.put("buckets", window.series().size());
        evidence.add(new EvidenceItem("E1", "current_window", "PV of the analysed window", windowData));

        Map<String, Object> baseline = new LinkedHashMap<>();
        baseline.put("from", anomaly.baseline().from());
        baseline.put("to", anomaly.baseline().to());
        baseline.put("totalPv", anomaly.baseline().pv());
        evidence.add(new EvidenceItem("E2", "baseline_window", "PV of the preceding equal window", baseline));

        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("status", anomaly.status());
        rule.put("direction", anomaly.direction());
        rule.put("changeRatio", anomaly.changeRatio());
        rule.put("threshold", anomaly.threshold());
        rule.put("baselineMinPv", anomaly.baselineMinPv());
        rule.put("note", anomaly.note());
        evidence.add(new EvidenceItem("E3", "anomaly_rule", "deterministic anomaly verdict", rule));

        Map<String, Object> integrity = new LinkedHashMap<>();
        integrity.put("known", window.integrity().known());
        integrity.put("lag", window.integrity().lag());
        integrity.put("note", window.integrity().note());
        evidence.add(new EvidenceItem("E4", "data_integrity", "consumer backlog hint", integrity));

        return evidence;
    }

    private Map<String, Object> buildFacts(TrafficWindow window, AnomalyResult anomaly) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("shortCode", window.shortCode());
        facts.put("from", window.from());
        facts.put("to", window.to());
        facts.put("granularity", window.granularity());
        facts.put("pv", window.pv());
        facts.put("baselinePv", anomaly.baseline().pv());
        facts.put("changeRatio", anomaly.changeRatio());
        facts.put("direction", anomaly.direction());
        facts.put("anomalyStatus", anomaly.status());
        facts.put("threshold", anomaly.threshold());
        facts.put("baselineMinPv", anomaly.baselineMinPv());
        facts.put("backlogKnown", window.integrity().known());
        facts.put("backlogLag", window.integrity().lag());
        facts.put("metricDefinition", TrafficWindow.DEFINITION);
        return facts;
    }

    private String buildPrompt(String shortCode, TrafficWindow window, List<EvidenceItem> evidence,
                               String question) {
        StringBuilder builder = new StringBuilder();
        builder.append("Question: ").append(question).append("\n\n");
        builder.append("Analysis session (enforced by the server):\n");
        builder.append("{\"shortCode\":\"").append(shortCode)
            .append("\",\"from\":\"").append(window.from())
            .append("\",\"to\":\"").append(window.to())
            .append("\",\"granularity\":\"").append(window.granularity()).append("\"}\n\n");
        builder.append("Server evidence (cite these ids only, numbers are authoritative):\n");
        for (EvidenceItem item : evidence) {
            builder.append(item.id()).append(" (").append(item.kind()).append("): ")
                .append(render(item)).append('\n');
        }
        builder.append("""

            Use the read-only tools when you need the series or the anomaly verdict.
            Cite evidence ids in every finding.

            Reply with ONE JSON object and nothing else - no markdown, no code fences, no commentary:
            {"summary": "...", "findings": [{"text": "...", "evidenceIds": ["E1"]}],
             "limitations": ["..."], "evidenceIds": ["E1", "E2"]}
            """);
        return builder.toString();
    }

    private String render(EvidenceItem item) {
        try {
            return jsonMapper.writeValueAsString(item.data());
        } catch (RuntimeException ex) {
            return String.valueOf(item.data());
        }
    }

    private long elapsedMs(long startedNanos) {
        return Duration.ofNanos(System.nanoTime() - startedNanos).toMillis();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
