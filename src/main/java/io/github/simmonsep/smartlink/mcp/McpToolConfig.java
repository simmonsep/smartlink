package io.github.simmonsep.smartlink.mcp;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the three read-only tools with the MCP server. Only this provider is exposed; nothing else in
 * the application is reachable through the protocol.
 */
@Configuration
public class McpToolConfig {

    @Bean
    public ToolCallbackProvider smartLinkToolCallbackProvider(SmartLinkMcpTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }
}
