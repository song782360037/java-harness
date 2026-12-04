package dev.javaharness.adapters.im;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 为 Bot 与主工作台模型注入 {@code send_im_notification} 工具，允许 AI 主动向已授权 IM 渠道推送消息或附件。 */
public final class ImNotificationTools implements WorkspaceTools {
    public static final String TOOL_NAME = "send_im_notification";
    private static final ObjectMapper JSON = new ObjectMapper();

    @FunctionalInterface
    public interface Notifier {
        String notify(String channelHint, String title, String message, String attachmentPath);
    }

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            TOOL_NAME,
            "主动向已配置且已授权的 IM 渠道（微信、企业微信、飞书、Telegram、QQ）推送一条通知消息或附带工作区文件/图片。",
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of(
                            "title",
                            Map.of("type", "string", "description", "通知标题（可选，1-80 字符）"),
                            "message",
                            Map.of("type", "string", "description", "通知正文（支持 Markdown，1-4000 字符）"),
                            "channel",
                            Map.of(
                                    "type",
                                    "string",
                                    "description",
                                    "可选：指定渠道名称或平台名（如 飞书、微信、telegram），留空则推送到所有订阅了工具通知的渠道"),
                            "attachmentPath",
                            Map.of("type", "string", "description", "可选：要随消息回传的本地文件或图片绝对路径（须位于工作区或资料库内）")),
                    "required",
                    List.of("message"),
                    "additionalProperties",
                    false));

    private final WorkspaceTools delegate;
    private final Notifier notifier;
    private final List<ToolDefinition> definitions;

    public ImNotificationTools(WorkspaceTools delegate, Notifier notifier) {
        this.delegate = delegate;
        this.notifier = notifier;
        var list = new ArrayList<>(delegate.definitions());
        boolean exists = list.stream().anyMatch(def -> TOOL_NAME.equals(def.name()));
        if (!exists && list.size() < 128) list.add(DEFINITION);
        this.definitions = List.copyOf(list);
    }

    @Override
    public String workspace() {
        return delegate.workspace();
    }

    @Override
    public List<ToolDefinition> definitions() {
        return definitions;
    }

    @Override
    public Result execute(ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
        if (!TOOL_NAME.equals(call.name())) {
            return delegate.execute(call, cancellation);
        }
        return runTool(call);
    }

    @Override
    public Result execute(String runId, ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
        if (!TOOL_NAME.equals(call.name())) {
            return delegate.execute(runId, call, cancellation);
        }
        return runTool(call);
    }

    private Result runTool(ToolCall call) {
        try {
            JsonNode args = JSON.readTree(call.arguments());
            String message = args.path("message").asText("").strip();
            if (message.isEmpty()) {
                return new Result(false, "message 不能为空");
            }
            String title = args.path("title").asText("").strip();
            String channel = args.path("channel").asText("").strip();
            String attachmentPath = args.path("attachmentPath").asText("").strip();
            String result = notifier.notify(channel, title, message, attachmentPath);
            return new Result(true, result);
        } catch (Exception error) {
            return new Result(false, "IM 通知发送失败：" + error.getMessage());
        }
    }
}
