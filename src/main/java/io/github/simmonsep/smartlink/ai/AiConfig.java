package io.github.simmonsep.smartlink.ai;

import io.github.simmonsep.smartlink.ai.offline.ScriptedChatModel;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * AI wiring.
 *
 * <p>The offline model is registered by default so the whole AI path can be exercised without credentials
 * ({@code app.ai.mode=offline}). With {@code app.ai.mode=openai}, {@code spring.ai.model.chat=openai} and
 * {@code OPENAI_API_KEY}, the hosted model from the Spring AI OpenAI starter is used instead.</p>
 */
@Configuration
public class AiConfig {

    @Bean
    @ConditionalOnProperty(name = "app.ai.mode", havingValue = "offline", matchIfMissing = true)
    public ChatModel scriptedChatModel() {
        return new ScriptedChatModel();
    }
}
