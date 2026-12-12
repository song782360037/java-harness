package dev.javaharness.core;

import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Each loop searches only its own already authorized, frozen tools. */
final class ToolCatalog {
    static final ToolDefinition SEARCH = new ToolDefinition(
            "search_tools",
            "按插件、服务、工具名或描述关键词查找工具。下一步加载匹配的前 8 项，替换上次结果。用完整名称缩小范围。",
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of("query", Map.of("type", "string", "maxLength", 128)),
                    "required",
                    List.of("query"),
                    "additionalProperties",
                    false));
    private final List<ToolDefinition> available;
    private final List<ToolDefinition> base;
    private final TokenBudget budget;
    private final int allowance;
    private List<ToolDefinition> current;

    ToolCatalog(AgentLoopRunner.Toolset tools, TokenBudget budget, int room) {
        this.available = tools.deferred();
        this.base = tools.definitions();
        this.current = base;
        this.budget = budget;
        this.allowance = Math.max(0, room / 2);
    }

    /** Snapshot used for both provider declarations and dispatch validation for a single step. */
    List<ToolDefinition> current() {
        var snapshot = current;
        current = base;
        return snapshot;
    }

    /** Load schemas for the next step only, with room reserved for task evidence. */
    WorkspaceTools.Result search(String arguments) {
        var args = Subagents.strings(arguments);
        if (args == null
                || args.size() != 1
                || args.getOrDefault("query", "").isBlank()
                || args.get("query").length() > 128) return new WorkspaceTools.Result(false, "需要 1–128 字符的 query");
        String query = args.get("query").strip().toLowerCase(Locale.ROOT);
        var next = new ArrayList<>(base);
        var matches = new ArrayList<String>();
        int remaining = allowance;
        int found = 0;
        for (var tool : available) {
            if (!tool.name().toLowerCase(Locale.ROOT).contains(query)
                    && !tool.description().toLowerCase(Locale.ROOT).contains(query)) continue;
            found++;
            if (matches.size() == 8 || next.size() >= ToolOutputs.MAX_REQUEST_TOOLS) continue;
            int tokens = budget.tools(List.of(tool));
            if (tokens > remaining) continue;
            remaining -= tokens;
            next.add(tool);
            matches.add(tool.name() + ": " + WorkingContext.excerpt(tool.description(), 180));
        }
        current = List.copyOf(next);
        if (matches.isEmpty()) return new WorkspaceTools.Result(false, found == 0 ? "未找到匹配工具，请调整关键词" : "匹配工具的定义超出可用预算");
        return new WorkspaceTools.Result(true, "匹配 " + found + " 项，下一步可用：\n" + String.join("\n", matches));
    }
}
