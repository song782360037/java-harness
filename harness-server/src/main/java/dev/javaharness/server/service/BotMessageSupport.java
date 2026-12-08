package dev.javaharness.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.adapters.attachment.AttachmentStore;
import dev.javaharness.adapters.bot.BotStore;
import dev.javaharness.adapters.bot.BotStore.Bot;
import dev.javaharness.adapters.bot.BotStore.Entry;
import dev.javaharness.adapters.bot.BotStore.MiniApp;
import dev.javaharness.adapters.bot.BotStore.Task;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.run.ApprovalMode;
import dev.javaharness.spi.run.RunInput;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Bot 消息附件落库、提示词拼装、建议提取与进度文案等无状态/轻量辅助。 */
final class BotMessageSupport {
    private static final Logger log = LoggerFactory.getLogger(BotMessageSupport.class);

    record PreparedAttachments(RunInput runInput, String attachmentsJson, String libraryNote) {}

    record ParsedReply(String body, String suggestionsJson) {}

    private BotMessageSupport() {}

    static PreparedAttachments prepareAttachments(
            Bot bot,
            List<String> ids,
            String fallbackJson,
            ComposerInputService composerInputs,
            Path libraryRoot,
            ObjectMapper json,
            Consumer<Runnable> writeTx,
            BotStore store) {
        if (ids == null || ids.isEmpty() || composerInputs == null) {
            return new PreparedAttachments(
                    RunInput.EMPTY, fallbackJson == null || fallbackJson.isBlank() ? "[]" : fallbackJson, "");
        }
        RunInput runInput = composerInputs.resolve(bot.chatSessionId(), "", List.of(), ids);
        var items = new ArrayList<Map<String, Object>>();
        var libraryPaths = new ArrayList<String>();
        for (String id : ids) {
            AttachmentStore.Stored stored = composerInputs.content(id);
            AttachmentStore.Attachment att = stored.attachment();
            String savedRel = saveAttachmentToLibrary(
                    bot.id(), att.id(), att.name(), stored.content(), libraryRoot, writeTx, store);
            if (!savedRel.isEmpty()) libraryPaths.add(savedRel);
            var meta = new LinkedHashMap<String, Object>();
            meta.put("id", att.id());
            meta.put("name", att.name());
            meta.put("mediaType", att.mediaType());
            meta.put("size", att.size());
            meta.put("libraryPath", savedRel);
            items.add(meta);
        }
        String attachmentsJson;
        try {
            attachmentsJson = json.writeValueAsString(items);
        } catch (Exception error) {
            attachmentsJson = "[]";
        }
        String note = libraryPaths.isEmpty()
                ? ""
                : "（用户附上的文件已同步存入资料库，后台任务可用 library_read 读取：" + String.join("、", libraryPaths) + "）";
        return new PreparedAttachments(runInput, attachmentsJson, note);
    }

    private static String saveAttachmentToLibrary(
            String botId,
            String attachmentId,
            String originalName,
            byte[] content,
            Path libraryRoot,
            Consumer<Runnable> writeTx,
            BotStore store) {
        try {
            String safeName = (originalName == null ? "file" : originalName)
                    .replace('\\', '/')
                    .replaceAll("^.*/", "")
                    .replaceAll("[^\\p{L}\\p{N}._ ()-]", "_");
            if (safeName.isBlank()) safeName = "file";
            String shortId = attachmentId.length() > 8 ? attachmentId.substring(0, 8) : attachmentId;
            Path dir = libraryRoot.resolve("uploads").resolve(shortId).normalize();
            Path target = dir.resolve(safeName).normalize();
            if (!target.startsWith(libraryRoot)) return "";
            Files.createDirectories(dir);
            Files.write(target, content);
            String rel = libraryRoot.relativize(target).toString().replace('\\', '/');
            writeTx.accept(() -> store.recordFile(botId, "", rel, content.length));
            return rel;
        } catch (IOException error) {
            log.warn("Could not mirror attachment {} to bot library", attachmentId, error);
            return "";
        }
    }

    static String resolveQuotePreview(BotStore store, String botId, Long quoteSeq) {
        if (quoteSeq == null) return "";
        Entry entry = store.entryBySeq(botId, quoteSeq);
        if (entry == null || entry.deleted()) return "";
        return clip(entry.content().replaceAll("\\s+", " ").strip(), 140);
    }

    static String buildMiniAppContextNote(BotStore store, String viewingMiniAppId, boolean fromMiniApp) {
        if (viewingMiniAppId == null || viewingMiniAppId.isBlank()) {
            return fromMiniApp ? "[提示：该消息来自小程序内直接发起]" : "";
        }
        try {
            MiniApp app = store.miniApp(viewingMiniAppId.strip());
            var sb = new StringBuilder();
            sb.append(fromMiniApp ? "[提示：用户正在小程序内直接发起请求：" : "[提示：用户当前屏幕上正打开着小程序：");
            sb.append("《")
                    .append(app.name())
                    .append("》（app_id=")
                    .append(app.id())
                    .append("，当前版本 v")
                    .append(app.version())
                    .append("）。");
            sb.append("若用户要求修改、扩展或修复它，请在 start_task 时传入 mini_app_id=\"")
                    .append(app.id())
                    .append("\"。]");
            return sb.toString();
        } catch (HarnessException ignored) {
            return "";
        }
    }

    static String enrichWithMiniAppContext(BotStore store, String instruction, String miniAppId) {
        if (miniAppId == null || miniAppId.isBlank()) return instruction;
        try {
            MiniApp app = store.miniApp(miniAppId.strip());
            return instruction
                    + "\n\n[目标小程序上下文：名称="
                    + app.name()
                    + "，app_id="
                    + app.id()
                    + "，当前版本=v"
                    + app.version()
                    + "，HTML 路径="
                    + app.htmlPath()
                    + "，数据路径="
                    + app.dataPath()
                    + "。请先用 library_read 查看当前页面与数据，修改后用 save_app(app_id=\""
                    + app.id()
                    + "\", change=\"一句话改动说明\", ...) 保存新版本。]";
        } catch (HarnessException ignored) {
            return instruction;
        }
    }

    static String combineNotes(String first, String second) {
        if (first == null || first.isBlank()) return second == null ? "" : second;
        if (second == null || second.isBlank()) return first;
        return first + "\n" + second;
    }

    static String buildUserPrompt(String text, Long quoteSeq, String quotePreview, String libraryNote) {
        var sb = new StringBuilder();
        if (quoteSeq != null && !quotePreview.isBlank()) {
            sb.append("[引用消息 #")
                    .append(quoteSeq)
                    .append("：")
                    .append(quotePreview)
                    .append("]\n\n");
        }
        if (!text.isEmpty()) {
            sb.append(text);
        }
        if (libraryNote != null && !libraryNote.isBlank()) {
            if (!sb.isEmpty()) sb.append("\n\n");
            sb.append(libraryNote);
        }
        return sb.isEmpty() ? "（用户发送了附件）" : sb.toString();
    }

    static String mergeQueued(List<BotOrchestrator.QueuedMessage> queued) {
        if (queued.size() == 1) return queued.getFirst().content();
        var sb = new StringBuilder();
        for (int i = 0; i < queued.size(); i++) {
            if (i > 0 && !queued.get(i).content().isBlank()) sb.append("\n\n");
            sb.append(queued.get(i).content());
        }
        return sb.toString();
    }

    static String formatTaskResult(
            Task task, Bot worker, boolean delegated, boolean completed, String output, String errorDetail) {
        var sb = new StringBuilder();
        if (delegated) {
            sb.append("[")
                    .append(worker.name())
                    .append("](bot:")
                    .append(worker.id())
                    .append(") ");
        }
        sb.append(completed ? "完成了后台任务" : "后台任务未完成")
                .append("「")
                .append(task.title())
                .append("」\n\n");
        if (completed) {
            sb.append(output.isEmpty() ? "（任务已完成，无额外输出）" : output);
        } else {
            sb.append("原因：").append(errorDetail);
            if (!output.isEmpty()) sb.append("\n\n部分输出：\n").append(output);
        }
        return sb.toString();
    }

    static ApprovalMode parseApprovalMode(String raw) {
        if (raw == null || raw.isBlank()) return ApprovalMode.SMART;
        try {
            return ApprovalMode.valueOf(raw.strip().toUpperCase());
        } catch (IllegalArgumentException error) {
            return ApprovalMode.SMART;
        }
    }

    static ParsedReply extractSuggestions(String raw, ObjectMapper json) {
        String[] lines = raw.split("\\r?\\n");
        if (lines.length == 0) return new ParsedReply(raw, "[]");
        String last = lines[lines.length - 1].strip();
        if ((last.startsWith("[建议:") || last.startsWith("[建议：")) && last.endsWith("]")) {
            String inner = last.substring(4, last.length() - 1).strip();
            var items = new ArrayList<String>();
            for (String part : inner.split("\\|")) {
                String clean = part.strip();
                if (!clean.isEmpty() && items.size() < 3) items.add(clean);
            }
            if (!items.isEmpty()) {
                var body = new StringBuilder();
                for (int i = 0; i < lines.length - 1; i++) {
                    if (i > 0) body.append('\n');
                    body.append(lines[i]);
                }
                try {
                    return new ParsedReply(body.toString().strip(), json.writeValueAsString(items));
                } catch (Exception ignored) {
                    return new ParsedReply(raw, "[]");
                }
            }
        }
        return new ParsedReply(raw, "[]");
    }

    static String friendlyToolStatus(String toolName) {
        if (toolName == null || toolName.isBlank()) return "";
        return switch (toolName) {
            case "web_search" -> "联网检索资料中…";
            case "web_fetch" -> "抓取网页正文中…";
            case "library_list", "library_search" -> "查阅资料库目录…";
            case "library_read" -> "阅读资料库文档…";
            case "library_write", "library_edit" -> "撰写与更新资料库文件…";
            case "save_app" -> "构建小程序页面…";
            case "update_app_data" -> "更新小程序数据…";
            case "use_skill" -> "加载技能包指引…";
            case "propose_command" -> "执行命令（按策略审批）…";
            case "read_file", "list_directory", "search_files" -> "检索工作区代码…";
            case "write_file", "edit_file" -> "修改工作区文件…";
            case "desktop_windows" -> "查看本机桌面窗口…";
            case "desktop_observe" -> "观测桌面界面与截图…";
            case "desktop_click" -> "执行桌面点击（按策略审批）…";
            case "desktop_type" -> "向桌面应用输入文本…";
            case "desktop_key" -> "发送桌面快捷键…";
            case "desktop_scroll" -> "滚动或拖拽桌面界面…";
            case "desktop_app" -> "控制本机桌面应用…";
            default -> toolName.contains("__") ? "调用扩展工具 " + toolName + "…" : "调用工具 " + toolName + "…";
        };
    }

    static String clip(String text, int max) {
        if (text == null) return "";
        String trimmed = text.strip();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "…";
    }
}
