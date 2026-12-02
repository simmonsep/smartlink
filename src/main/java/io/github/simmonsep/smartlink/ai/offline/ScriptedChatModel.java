package io.github.simmonsep.smartlink.ai.offline;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * Offline model stand-in used when no provider is authorised.
 *
 * <p>It is a real {@link ChatModel}: the tool calling loop, tool argument validation, structured output
 * conversion and evidence validation all run through the same Spring AI machinery as with a hosted model.
 * The only difference is determinism: it asks for {@code get_traffic_stats} first, then renders a summary
 * from the tool result and the evidence ids the server placed in the prompt.</p>
 */
public class ScriptedChatModel implements ChatModel {

    private static final Pattern SHORT_CODE = Pattern.compile("\"shortCode\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern FROM = Pattern.compile("\"from\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern TO = Pattern.compile("\"to\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern EVIDENCE_ID = Pattern.compile("\\bE\\d+\\b");
    private static final Pattern TOTAL_PV = Pattern.compile("\"totalPv\"\\s*:\\s*(\\d+)");

    @Override
    public ChatResponse call(Prompt prompt) {
        ToolResponseMessage toolResponse = findToolResponse(prompt);
        if (toolResponse == null) {
            return new ChatResponse(List.of(new Generation(toolCallMessage(prompt))));
        }
        return new ChatResponse(List.of(new Generation(new AssistantMessage(draftJson(prompt, toolResponse)))));
    }

    @Override
    public ChatOptions getDefaultOptions() {
        return ChatOptions.builder().build();
    }

    private ToolResponseMessage findToolResponse(Prompt prompt) {
        for (Message message : prompt.getInstructions()) {
            if (message instanceof ToolResponseMessage toolResponse) {
                return toolResponse;
            }
        }
        return null;
    }

    private AssistantMessage toolCallMessage(Prompt prompt) {
        String text = prompt.getContents();
        String arguments = """
            {"shortCode":"%s","from":"%s","to":"%s","granularity":"HOUR"}
            """.formatted(extract(SHORT_CODE, text), extract(FROM, text), extract(TO, text)).trim();

        AssistantMessage.ToolCall call =
            new AssistantMessage.ToolCall("scripted-call-1", "function", "get_traffic_stats", arguments);
        return AssistantMessage.builder().content("").toolCalls(List.of(call)).build();
    }

    private String draftJson(Prompt prompt, ToolResponseMessage toolResponse) {
        String text = prompt.getContents();
        long currentPv = nthNumber(text, 0);
        long baselinePv = nthNumber(text, 1);

        List<String> ids = new ArrayList<>();
        Matcher matcher = EVIDENCE_ID.matcher(text);
        while (matcher.find()) {
            if (!ids.contains(matcher.group())) {
                ids.add(matcher.group());
            }
        }
        if (ids.isEmpty()) {
            ids = List.of("E2");
        }
        String toolSummary = toolResponse.getResponses().isEmpty()
            ? "" : String.valueOf(toolResponse.getResponses().get(0).responseData());

        String summary = "离线脚本模型：窗口 PV=" + currentPv + "，基线 PV=" + baselinePv
            + "；结论仅引用服务端证据。";
        String findings = """
            [{"text":"窗口内 PV 为 %d，取自工具返回的统计结果。","evidenceIds":["E2"]},\
            {"text":"基线窗口 PV 为 %d，异常判定由服务端规则给出（E4）。","evidenceIds":["E3","E4"]}]
            """.formatted(currentPv, baselinePv).trim();
        String limitations = toolSummary.isBlank()
            ? "[\"工具返回为空，未取得时间序列。\"]"
            : "[\"离线脚本化模型，仅用于链路验证；正式结论需已授权模型复跑。\"]";
        String quotedIds = ids.stream().map(id -> "\"" + id + "\"").reduce((a, b) -> a + "," + b).orElse("");

        return """
            {"summary":"%s","findings":%s,"limitations":%s,"evidenceIds":[%s]}
            """.formatted(summary, findings, limitations, quotedIds).trim();
    }

    private long nthNumber(String text, int index) {
        Matcher matcher = TOTAL_PV.matcher(text);
        long value = 0;
        int seen = 0;
        while (matcher.find()) {
            value = Long.parseLong(matcher.group(1));
            if (seen == index) {
                return value;
            }
            seen++;
        }
        return value;
    }

    private String extract(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1) : "";
    }
}
