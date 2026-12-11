package dev.javaharness.core;

import static org.junit.jupiter.api.Assertions.*;

import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BrowserSubagentTest {
    @Test
    void delegateToolOffersBrowserRoleWhenBrowserToolsPresent() {
        WorkspaceTools tools = new WorkspaceTools() {
            @Override
            public String workspace() {
                return "";
            }

            @Override
            public List<ToolDefinition> definitions() {
                return List.of(
                        new ToolDefinition("read_file", "read", Map.of("type", "object")),
                        new ToolDefinition("browser_navigate", "nav", Map.of("type", "object")),
                        new ToolDefinition("browser_snapshot", "snap", Map.of("type", "object")));
            }

            @Override
            public Result execute(ToolCall call, ModelProvider.Cancellation cancellation) {
                return new Result(true, "ok:" + call.name());
            }
        };

        assertTrue(Subagents.hasBrowserTools(tools));
        assertFalse(Subagents.hasDesktopTools(tools));

        ToolDefinition def = Subagents.definition(false, true);
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) def.parameters().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> agentProp = (Map<String, Object>) props.get("agent");
        assertEquals(List.of("explore", "general", "browser"), agentProp.get("enum"));

        Subagents.Request parsed = Subagents.parse(
                "{\"agent\":\"browser\",\"description\":\"验证页面\",\"prompt\":\"打开 localhost:5173 检查控制台报错\"}",
                false,
                true);
        assertEquals("browser", parsed.agent());

        WorkspaceTools scoped = Subagents.tools(tools, Subagents.BROWSER);
        assertEquals(
                List.of("browser_navigate", "browser_snapshot"),
                scoped.definitions().stream().map(ToolDefinition::name).toList());
        assertFalse(Subagents.tools(tools, Subagents.EXPLORE).definitions().stream()
                .anyMatch(d -> d.name().startsWith("browser_")));
    }
}
