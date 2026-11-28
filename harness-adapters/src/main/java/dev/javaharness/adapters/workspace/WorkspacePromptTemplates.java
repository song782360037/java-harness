package dev.javaharness.adapters.workspace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 扫描工作区中的项目级快捷任务模板（优先 `.harness/prompts/*.md`，兼容 `.claude/commands/*.md`）。
 * 跳过符号链接与超限文件，确保读取安全、确定且有界。
 */
public final class WorkspacePromptTemplates {
    private static final int MAX_TEMPLATES = 32;
    private static final int MAX_FILE_BYTES = 16 * 1024;
    private static final List<String> TEMPLATE_DIRS = List.of(".harness/prompts", ".claude/commands");

    public record PromptTemplate(
            String id, String title, String description, String content, String sourcePath) {}

    private WorkspacePromptTemplates() {}

    public static List<PromptTemplate> load(String workspace) {
        return load(WorkspaceRoots.directories(workspace));
    }

    public static List<PromptTemplate> load(List<String> directories) {
        if (directories == null || directories.isEmpty()) return List.of();
        Map<String, PromptTemplate> byId = new LinkedHashMap<>();
        for (int i = 0; i < directories.size() && byId.size() < MAX_TEMPLATES; i++) {
            String dir = directories.get(i);
            if (dir == null || dir.isBlank()) continue;
            Path root;
            try {
                root = Path.of(dir).toRealPath();
            } catch (IOException error) {
                continue;
            }
            String rootPrefix = directories.size() > 1 ? "@" + (i + 1) + "/" : "";
            for (String relDir : TEMPLATE_DIRS) {
                if (byId.size() >= MAX_TEMPLATES) break;
                scanDirectory(root, relDir, rootPrefix, byId);
            }
        }
        return List.copyOf(byId.values());
    }

    private static void scanDirectory(
            Path root, String relativeDir, String rootPrefix, Map<String, PromptTemplate> out) {
        Path base = root.resolve(relativeDir).normalize();
        if (!base.startsWith(root) || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> candidates = new ArrayList<>();
        try (var walk = Files.walk(base, 2)) {
            walk.filter(path -> !Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                    .sorted(Comparator.comparing(path -> base.relativize(path).toString().replace('\\', '/')))
                    .forEach(candidates::add);
        } catch (IOException error) {
            return;
        }
        for (Path file : candidates) {
            if (out.size() >= MAX_TEMPLATES) break;
            try {
                Path realFile = file.toRealPath();
                if (!realFile.startsWith(root)) continue;
                if (Files.size(realFile) > MAX_FILE_BYTES) continue;
                String raw = Files.readString(realFile, StandardCharsets.UTF_8);
                String rel = base.relativize(file).toString().replace('\\', '/');
                String stem = rel.substring(0, rel.length() - 3);
                String id = normalizeId(stem);
                if (id.isEmpty() || out.containsKey(id)) continue;
                Parsed parsed = parseMarkdown(raw, id);
                if (parsed.body().isBlank()) continue;
                String sourcePath = rootPrefix + relativeDir + "/" + rel;
                out.put(id, new PromptTemplate(id, parsed.title(), parsed.description(), parsed.body(), sourcePath));
            } catch (IOException ignored) {
                /* 跳过不可读或非 UTF-8 文件。 */
            }
        }
    }

    private record Parsed(String title, String description, String body) {}

    static Parsed parseMarkdown(String raw, String fallbackTitle) {
        String text = raw == null ? "" : raw.replace("\r\n", "\n");
        String title = "";
        String description = "";
        String body = text;
        if (text.startsWith("---\n")) {
            int end = text.indexOf("\n---\n", 4);
            if (end > 0) {
                String fm = text.substring(4, end);
                body = text.substring(end + 5).strip();
                for (String line : fm.split("\n")) {
                    int colon = line.indexOf(':');
                    if (colon <= 0) continue;
                    String key = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
                    String val = unquote(line.substring(colon + 1).strip());
                    if ((key.equals("title") || key.equals("name")) && title.isEmpty()) title = val;
                    if (key.equals("description") && description.isEmpty()) description = val;
                }
            }
        } else {
            body = text.strip();
        }
        if (title.isEmpty() || description.isEmpty()) {
            for (String line : body.split("\n")) {
                String trimmed = line.strip();
                if (trimmed.isEmpty()) continue;
                if (trimmed.startsWith("#")) {
                    String heading = trimmed.replaceFirst("^#+\\s*", "").strip();
                    if (title.isEmpty()) title = heading;
                    else if (description.isEmpty()) description = heading;
                } else if (description.isEmpty()) {
                    description = trimmed;
                }
                if (!title.isEmpty() && !description.isEmpty()) break;
            }
        }
        if (title.isEmpty()) title = fallbackTitle;
        if (description.isEmpty()) description = title;
        if (title.length() > 80) title = title.substring(0, 80) + "…";
        if (description.length() > 140) description = description.substring(0, 140) + "…";
        return new Parsed(title, description, body);
    }

    private static String unquote(String value) {
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1).strip();
        }
        return value;
    }

    static String normalizeId(String stem) {
        String lower = stem.toLowerCase(Locale.ROOT).replace('/', ':').replace(' ', '-');
        String cleaned = lower.replaceAll("[^a-z0-9:_-]", "");
        cleaned = cleaned.replaceAll("^[:_-]+|[:_-]+$", "");
        return cleaned.length() > 48 ? cleaned.substring(0, 48) : cleaned;
    }
}
