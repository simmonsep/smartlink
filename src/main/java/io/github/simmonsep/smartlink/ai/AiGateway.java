package io.github.simmonsep.smartlink.ai;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Resolves the chat client lazily.
 *
 * <p>A deployment without model credentials must still start and serve every non-AI feature; the analysis
 * endpoint then answers {@code MODEL_UNAVAILABLE} with the server-side facts attached.</p>
 */
@Component
public class AiGateway {

    public static final String SYSTEM_PROMPT = """
        You are a traffic analyst for a URL shortener.
        You receive server-generated evidence with stable ids (E1, E2, ...).
        Rules:
        1. Use only the numbers contained in the evidence. Never compute or invent a number.
        2. Cite the evidence ids that support every finding.
        3. Mark speculation explicitly as unverified.
        4. Answer in the language of the question, and keep the summary under 120 words.
        """;

    private final ObjectProvider<ChatModel> chatModels;
    private final String mode;
    private final String modelId;

    private volatile ChatClient client;

    public AiGateway(
        ObjectProvider<ChatModel> chatModels,
        @Value("${app.ai.mode}") String mode,
        @Value("${app.ai.model-id}") String modelId
    ) {
        this.chatModels = chatModels;
        this.mode = mode;
        this.modelId = modelId;
    }

    /**
     * @return a configured client, or {@code null} when no model provider is available
     */
    public ChatClient client() {
        ChatClient current = client;
        if (current != null) {
            return current;
        }
        ChatModel model = chatModels.getIfAvailable();
        if (model == null) {
            return null;
        }
        synchronized (this) {
            if (client == null) {
                // Tool execution is an advisor in Spring AI 2.0: a manually built ChatClient must register
                // it explicitly, otherwise the model's tool call is returned as an empty answer.
                client = ChatClient.builder(model)
                    .defaultSystem(SYSTEM_PROMPT)
                    .defaultAdvisors(ToolCallingAdvisor.builder().build())
                    .build();
            }
            return client;
        }
    }

    /**
     * @return the raw model, or {@code null} when no provider is available
     */
    public ChatModel model() {
        return chatModels.getIfAvailable();
    }

    public String provider() {
        return mode;
    }

    public String modelId() {
        return modelId;
    }
}
