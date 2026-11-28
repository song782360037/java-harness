package dev.javaharness.server.service;

import dev.javaharness.server.service.BotSkillService.SkillFileContent;
import dev.javaharness.spi.HarnessException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Bot 技能包来源拉取（GitHub / 本地文件夹 / ZIP）、SKILL.md 解析校验、安全路径防护与原子落盘。 */
final class BotSkillPackageLoader {
    static final String SKILL_FILE = BotSkillService.SKILL_FILE;
    static final int MAX_FILES_PER_SKILL = 500;
    static final long MAX_BYTES_PER_SKILL = 20L * 1024 * 1024;
    static final long MAX_ARCHIVE_BYTES = 60L * 1024 * 1024;
    static final long MAX_UNPACKED_BYTES = 100L * 1024 * 1024;
    static final int MAX_FOLDER_ENTRIES = 3000;
    static final int MAX_PREVIEW_BYTES = 400_000;

    private static final Pattern SKILL_NAME = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,119}$");
    private static final Pattern GITHUB_URL = Pattern.compile(
            "^https://(?:www\\.)?github\\.com/([\\w.-]+)/([\\w.-]+?)(?:\\.git)?(?:/(?:tree|blob)/([^?#]+?))?/?(?:[?#].*)?$");
    private static final Set<String> ALLOWED_DOWNLOAD_HOSTS =
            Set.of("github.com", "www.github.com", "codeload.github.com", "objects.githubusercontent.com");
    private static final Set<String> JUNK_NAMES =
            Set.of(".git", ".DS_Store", "__MACOSX", "node_modules", "__pycache__");
    private static final Set<String> SCRIPT_EXTENSIONS = Set.of(
            "sh", "bash", "zsh", "py", "js", "mjs", "cjs", "ts", "ps1", "bat", "cmd", "rb", "pl", "php");

    record ParsedPackage(
            String name,
            String description,
            String version,
            int fileCount,
            List<String> scripts,
            long totalBytes,
            boolean userInvoked,
            boolean internal) {}

    record CandidateBundle(
            Map<String, byte[]> files,
            String sourceKind,
            String sourceRepo,
            String sourceRef,
            String sourcePrefix,
            String rootName) {}

    private final HttpClient httpClient;

    BotSkillPackageLoader() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    CandidateBundle loadSource(String rawSource) {
        String source = rawSource == null ? "" : rawSource.strip();
        if (source.isEmpty()) throw new HarnessException("INVALID", "请提供 GitHub 链接或本机技能文件夹路径");
        Matcher gh = GITHUB_URL.matcher(source);
        if (gh.matches()) {
            return loadFromGitHub(gh.group(1), gh.group(2), gh.group(3));
        }
        if (source.startsWith("http://") || source.startsWith("https://")) {
            throw new HarnessException("INVALID", "在线安装目前仅支持公开的 https://github.com/ 仓库链接");
        }
        return loadFromLocalFolder(source);
    }

    private CandidateBundle loadFromGitHub(String owner, String repo, String afterTree) {
        List<String> parts = new ArrayList<>();
        if (afterTree != null && !afterTree.isBlank()) {
            String decoded = URLDecoder.decode(afterTree, StandardCharsets.UTF_8);
            for (String p : decoded.split("/")) {
                if (!p.isBlank()) parts.add(p);
            }
        }
        List<Integer> refLengths = new ArrayList<>();
        if (parts.isEmpty()) {
            refLengths.add(0);
        } else {
            int max = Math.min(3, parts.size());
            for (int len = 1; len <= max; len++) refLengths.add(len);
        }
        for (int len : refLengths) {
            String ref = len == 0 ? "HEAD" : String.join("/", parts.subList(0, len));
            String pointed = len < parts.size() ? String.join("/", parts.subList(len, parts.size())) : "";
            pointed = pointed.replaceFirst("(?i)/?SKILL\\.md$", "").replaceFirst("/$", "");
            String url = "https://github.com/" + owner + "/" + repo + "/archive/" + ref + ".zip";
            byte[] archive = downloadGitHubArchive(url);
            if (archive != null) {
                Map<String, byte[]> files = unpackZipBytes(archive, pointed);
                if (files.isEmpty()) {
                    throw new HarnessException("NOT_FOUND", "仓库 " + owner + "/" + repo + " 中未找到路径：" + pointed);
                }
                String rootName = pointed.isEmpty() ? repo : pointed.substring(pointed.lastIndexOf('/') + 1);
                return new CandidateBundle(files, "GITHUB", owner + "/" + repo, ref, pointed, rootName);
            }
        }
        throw new HarnessException("NOT_FOUND", "在 GitHub 上找不到该公开仓库或分支（私有仓库暂不支持直接拉取）");
    }

    private byte[] downloadGitHubArchive(String initialUrl) {
        String currentUrl = initialUrl;
        for (int hops = 0; hops < 6; hops++) {
            URI uri = URI.create(currentUrl);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || !ALLOWED_DOWNLOAD_HOSTS.contains(host)) {
                throw new HarnessException("INVALID", "拒绝访问非 GitHub 域名：" + host);
            }
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(60))
                    .header("User-Agent", "JavaHarness-BotSkills/1.0")
                    .GET()
                    .build();
            try {
                HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                int status = resp.statusCode();
                if (status == 404) {
                    resp.body().close();
                    return null;
                }
                if (status >= 300 && status < 400) {
                    String location = resp.headers().firstValue("Location").orElse("");
                    resp.body().close();
                    if (location.isBlank()) throw new HarnessException("UNAVAILABLE", "GitHub 重定向缺少目标地址");
                    currentUrl = uri.resolve(location).toString();
                    continue;
                }
                if (status < 200 || status >= 300) {
                    resp.body().close();
                    throw new HarnessException("UNAVAILABLE", "GitHub 下载失败（HTTP " + status + "）");
                }
                try (InputStream in = resp.body()) {
                    return readLimited(in, MAX_ARCHIVE_BYTES, "仓库压缩包超过 60 MB 上限，请指向具体技能子目录链接");
                }
            } catch (HarnessException error) {
                throw error;
            } catch (Exception error) {
                throw new HarnessException("UNAVAILABLE", "连接 GitHub 失败：" + error.getMessage());
            }
        }
        throw new HarnessException("UNAVAILABLE", "GitHub 下载重定向次数过多");
    }

    private CandidateBundle loadFromLocalFolder(String input) {
        String expanded = input;
        if (expanded.equals("~") || expanded.startsWith("~/") || expanded.startsWith("~\\")) {
            expanded = System.getProperty("user.home") + expanded.substring(1);
        }
        Path root = Path.of(expanded).toAbsolutePath().normalize();
        if (!Files.exists(root)) throw new HarnessException("NOT_FOUND", "本地路径不存在：" + root);
        if (Files.isRegularFile(root)) {
            String lower = root.getFileName().toString().toLowerCase(Locale.ROOT);
            if (lower.endsWith(".zip") || lower.endsWith(".skill")) {
                try {
                    long size = Files.size(root);
                    if (size > MAX_ARCHIVE_BYTES) throw new HarnessException("INVALID", "压缩包超过 60 MB 上限");
                    byte[] raw = Files.readAllBytes(root);
                    String baseName = root.getFileName().toString().replaceFirst("(?i)\\.(zip|skill)$", "");
                    return new CandidateBundle(unpackZipBytes(raw, ""), "LOCAL", "", "", root.toString(), baseName);
                } catch (IOException error) {
                    throw new HarnessException("UNAVAILABLE", "无法读取本地压缩包");
                }
            }
            throw new HarnessException("INVALID", "请提供技能文件夹路径或 .zip / .skill 压缩包路径");
        }
        if (!Files.isDirectory(root)) throw new HarnessException("INVALID", "路径不是有效文件夹：" + root);

        var files = new LinkedHashMap<String, byte[]>();
        long totalBytes = 0;
        int visited = 0;
        try {
            var stack = new ArrayList<Path>();
            stack.add(root);
            while (!stack.isEmpty()) {
                Path dir = stack.removeLast();
                try (var stream = Files.list(dir)) {
                    for (Path entry : stream.toList()) {
                        if (++visited > MAX_FOLDER_ENTRIES) {
                            throw new HarnessException(
                                    "INVALID", "文件夹内容过多（超过 " + MAX_FOLDER_ENTRIES + " 项），请直接指向技能子目录");
                        }
                        String name = entry.getFileName().toString();
                        if (isJunkSegment(name) || Files.isSymbolicLink(entry)) continue;
                        if (Files.isDirectory(entry)) {
                            stack.add(entry);
                        } else if (Files.isRegularFile(entry)) {
                            String rel = root.relativize(entry).toString().replace('\\', '/');
                            checkRelativePath(rel);
                            long sz = Files.size(entry);
                            totalBytes += sz;
                            if (totalBytes > MAX_UNPACKED_BYTES) {
                                throw new HarnessException("INVALID", "文件夹总体积超过 100 MB 上限");
                            }
                            files.put(rel, Files.readAllBytes(entry));
                        }
                    }
                }
            }
        } catch (HarnessException error) {
            throw error;
        } catch (IOException error) {
            throw new HarnessException("UNAVAILABLE", "扫描本地技能文件夹失败：" + error.getMessage());
        }
        String rootName = root.getFileName() == null ? "skill" : root.getFileName().toString();
        return new CandidateBundle(files, "LOCAL", "", "", root.toString(), rootName);
    }

    static Map<String, byte[]> unpackZipBytes(byte[] zipBytes, String stripSubdirAfterTop) {
        var rawEntries = new LinkedHashMap<String, byte[]>();
        long totalUnpacked = 0;
        try (var zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName().replace('\\', '/');
                while (name.startsWith("/")) name = name.substring(1);
                if (name.isEmpty() || hasJunkSegment(name)) continue;
                checkRelativePath(name);
                byte[] data = readLimited(zis, MAX_BYTES_PER_SKILL, "压缩包中单个文件过大");
                totalUnpacked += data.length;
                if (totalUnpacked > MAX_UNPACKED_BYTES) {
                    throw new HarnessException("INVALID", "解压总大小超过 100 MB 安全上限");
                }
                rawEntries.put(name, data);
            }
        } catch (HarnessException error) {
            throw error;
        } catch (IOException error) {
            throw new HarnessException("INVALID", "无法解析 ZIP 压缩包：" + error.getMessage());
        }
        if (rawEntries.isEmpty()) return Map.of();

        String commonTop = findCommonTopDirectory(rawEntries.keySet());
        var normalized = new LinkedHashMap<String, byte[]>();
        String subPrefix = stripSubdirAfterTop == null || stripSubdirAfterTop.isBlank()
                ? ""
                : stripSubdirAfterTop.replaceFirst("^/+", "").replaceFirst("/+$", "") + "/";

        for (var e : rawEntries.entrySet()) {
            String path = e.getKey();
            if (commonTop != null && path.startsWith(commonTop + "/")) {
                path = path.substring(commonTop.length() + 1);
            }
            if (!subPrefix.isEmpty()) {
                if (!path.startsWith(subPrefix)) continue;
                path = path.substring(subPrefix.length());
            }
            if (path.isEmpty() || hasJunkSegment(path)) continue;
            checkRelativePath(path);
            normalized.put(path, e.getValue());
        }
        return normalized;
    }

    static String findCommonTopDirectory(Set<String> paths) {
        String top = null;
        for (String p : paths) {
            int slash = p.indexOf('/');
            if (slash <= 0) return null;
            String candidate = p.substring(0, slash);
            if (top == null) top = candidate;
            else if (!top.equals(candidate)) return null;
        }
        return top;
    }

    static List<String> findSkillFolders(Set<String> paths) {
        if (paths.contains(SKILL_FILE)) return List.of("");
        var folders = new ArrayList<String>();
        for (String p : paths) {
            int slash = p.lastIndexOf('/');
            String base = slash >= 0 ? p.substring(slash + 1) : p;
            if (SKILL_FILE.equals(base)) {
                folders.add(slash >= 0 ? p.substring(0, slash) : "");
            }
        }
        folders.sort(String::compareTo);
        var outermost = new ArrayList<String>();
        for (String f : folders) {
            boolean nested = false;
            for (String outer : outermost) {
                if (outer.isEmpty() || f.startsWith(outer + "/")) {
                    nested = true;
                    break;
                }
            }
            if (!nested) outermost.add(f);
        }
        return outermost;
    }

    static ParsedPackage validatePackage(Map<String, byte[]> files, String folderName) {
        byte[] skillBytes = files.get(SKILL_FILE);
        if (skillBytes == null) throw new HarnessException("INVALID", "缺少 " + SKILL_FILE);
        if (files.size() > MAX_FILES_PER_SKILL) {
            throw new HarnessException("INVALID", "技能文件数超过上限（" + MAX_FILES_PER_SKILL + " 个）");
        }
        long totalBytes = 0;
        var seenCaseInsensitive = new HashMap<String, String>();
        var scripts = new ArrayList<String>();
        for (var e : files.entrySet()) {
            String rel = e.getKey();
            checkRelativePath(rel);
            String folded = Normalizer.normalize(rel, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
            String clash = seenCaseInsensitive.putIfAbsent(folded, rel);
            if (clash != null) {
                throw new HarnessException("INVALID", "存在大小写冲突的文件路径：" + clash + " 与 " + rel);
            }
            totalBytes += e.getValue().length;
            if (isScriptPath(rel)) scripts.add(rel);
        }
        if (totalBytes > MAX_BYTES_PER_SKILL) {
            throw new HarnessException("INVALID", "单个技能总大小超过 20 MB 上限");
        }
        scripts.sort(String::compareTo);

        String md = new String(skillBytes, StandardCharsets.UTF_8);
        Map<String, String> fm = parseFrontmatter(md);
        String name = fm.getOrDefault("name", folderName == null ? "" : folderName).strip();
        if (!SKILL_NAME.matcher(name).matches()) {
            throw new HarnessException("INVALID", "技能名不合法（仅允许字母、数字、点、横杠与下划线）：" + name);
        }
        String desc = fm.getOrDefault("description", "").strip();
        if (desc.isEmpty()) {
            throw new HarnessException("INVALID", "SKILL.md 缺少 description 字段");
        }
        if (desc.length() > 900) desc = desc.substring(0, 900);
        String version = fm.getOrDefault("version", fm.getOrDefault("metadata.version", "")).strip();
        if (version.length() > 60) version = version.substring(0, 60);
        boolean userInvoked = "true".equalsIgnoreCase(fm.getOrDefault("disable-model-invocation", ""));
        String internalVal = fm.getOrDefault("metadata.internal", "");
        boolean internal = "true".equalsIgnoreCase(internalVal) || "1".equals(internalVal);
        return new ParsedPackage(
                name, desc, version, files.size(), List.copyOf(scripts), totalBytes, userInvoked, internal);
    }

    static Map<String, String> parseFrontmatter(String markdown) {
        var result = new LinkedHashMap<String, String>();
        if (markdown == null) return result;
        String text = markdown.startsWith("\uFEFF") ? markdown.substring(1) : markdown;
        if (!text.startsWith("---\n") && !text.startsWith("---\r\n")) return result;
        int start = text.indexOf('\n') + 1;
        int end = findFrontmatterEnd(text, start);
        if (end < 0) return result;
        String[] lines = text.substring(start, end).split("\\r?\\n");
        Pattern pairRe = Pattern.compile("^([\\w-]+):\\s*(.*)$");
        Pattern nestedRe = Pattern.compile("^\\s+([\\w-]+):\\s*(.*)$");
        for (int i = 0; i < lines.length; i++) {
            Matcher m = pairRe.matcher(lines[i]);
            if (!m.matches()) continue;
            String key = m.group(1);
            String val = m.group(2).strip();
            var indented = new ArrayList<String>();
            while (i + 1 < lines.length
                    && (lines[i + 1].isBlank() || Character.isWhitespace(lines[i + 1].charAt(0)))) {
                indented.add(lines[++i]);
            }
            if (val.matches("^[|>][-+]?$")) {
                var trimmed = new ArrayList<String>();
                for (String line : indented) trimmed.add(line.strip());
                String joined = val.startsWith("|")
                        ? String.join("\n", trimmed).strip()
                        : trimmed.stream().filter(s -> !s.isEmpty()).reduce((a, b) -> a + " " + b).orElse("");
                result.put(key, joined);
            } else if (val.isEmpty()) {
                for (String line : indented) {
                    Matcher nm = nestedRe.matcher(line);
                    if (nm.matches()) result.put(key + "." + nm.group(1), unquoteYamlScalar(nm.group(2)));
                }
            } else {
                var parts = new ArrayList<String>();
                parts.add(val);
                for (String line : indented) {
                    if (!line.isBlank()) parts.add(line.strip());
                }
                result.put(key, unquoteYamlScalar(String.join(" ", parts).strip()));
            }
        }
        return result;
    }

    static String extractSkillBody(String markdown) {
        if (markdown == null) return "";
        String text = markdown.startsWith("\uFEFF") ? markdown.substring(1) : markdown;
        if (!text.startsWith("---\n") && !text.startsWith("---\r\n")) return text.strip();
        int start = text.indexOf('\n') + 1;
        int end = findFrontmatterEnd(text, start);
        if (end < 0) return text.strip();
        int after = text.indexOf('\n', end);
        return after < 0 ? "" : text.substring(after + 1).strip();
    }

    private static int findFrontmatterEnd(String text, int start) {
        int idx = start;
        while (idx < text.length()) {
            int nl = text.indexOf('\n', idx);
            String line = (nl < 0 ? text.substring(idx) : text.substring(idx, nl)).strip();
            if ("---".equals(line)) return idx;
            if (nl < 0) break;
            idx = nl + 1;
        }
        return -1;
    }

    private static String unquoteYamlScalar(String value) {
        String s = value.strip();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
        }
        if (s.length() >= 2 && s.startsWith("'") && s.endsWith("'")) {
            return s.substring(1, s.length() - 1).replace("''", "'");
        }
        return s.replaceAll("\\s+#.*$", "").strip();
    }

    static void placeFilesAtomically(
            Path skillsRoot, Path target, String offerId, String skillName, Map<String, byte[]> files) {
        Path staging = skillsRoot.resolve(".staging-" + offerId + "-" + skillName).normalize();
        Path replaced = skillsRoot.resolve(".staging-" + offerId + "-" + skillName + "-old").normalize();
        try {
            Files.createDirectories(staging);
            for (var e : files.entrySet()) {
                Path out = staging.resolve(e.getKey()).normalize();
                if (!out.startsWith(staging)) throw new HarnessException("INVALID", "非法技能文件路径：" + e.getKey());
                if (out.getParent() != null) Files.createDirectories(out.getParent());
                Files.write(out, e.getValue());
            }
            if (target.getParent() != null) Files.createDirectories(target.getParent());
            if (Files.exists(target)) {
                deleteTreeQuietly(replaced);
                Files.move(target, replaced);
            }
            Files.move(staging, target);
            deleteTreeQuietly(replaced);
        } catch (IOException error) {
            deleteTreeQuietly(staging);
            if (Files.exists(replaced) && !Files.exists(target)) {
                try {
                    Files.move(replaced, target);
                } catch (IOException ignored) {
                    // Best effort rollback.
                }
            }
            throw new HarnessException("UNAVAILABLE", "写入技能文件失败：" + error.getMessage());
        }
    }

    static SkillFileContent toFileContent(String rel, byte[] data) {
        if (data.length > MAX_PREVIEW_BYTES) {
            return new SkillFileContent(rel, null, false, true, data.length);
        }
        int checkLen = Math.min(data.length, 8000);
        for (int i = 0; i < checkLen; i++) {
            if (data[i] == 0) {
                return new SkillFileContent(rel, null, true, false, data.length);
            }
        }
        return new SkillFileContent(rel, new String(data, StandardCharsets.UTF_8), false, false, data.length);
    }

    private static byte[] readLimited(InputStream in, long maxBytes, String errMsg) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) throw new HarnessException("INVALID", errMsg);
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    static void checkRelativePath(String path) {
        if (path == null || path.isEmpty() || path.contains("\\") || path.contains(":")) {
            throw new HarnessException("INVALID", "存在不安全的技能文件路径：" + path);
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new HarnessException("INVALID", "存在不安全的技能文件路径：" + path);
            }
        }
    }

    static String normalizeRelPath(String raw) {
        String p = raw == null ? "" : raw.replace('\\', '/').strip();
        while (p.startsWith("/")) p = p.substring(1);
        return p;
    }

    static boolean hasJunkSegment(String path) {
        for (String part : path.split("/")) {
            if (isJunkSegment(part)) return true;
        }
        return false;
    }

    static boolean isJunkSegment(String part) {
        return JUNK_NAMES.contains(part) || part.startsWith("._");
    }

    static boolean isScriptPath(String path) {
        int dot = path.lastIndexOf('.');
        if (dot < 0 || dot == path.length() - 1) return false;
        return SCRIPT_EXTENSIONS.contains(path.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    static String joinRepoPath(String a, String b) {
        String left = a == null ? "" : a.strip();
        String right = b == null ? "" : b.strip();
        if (left.isEmpty()) return right;
        if (right.isEmpty()) return left;
        return left + "/" + right;
    }

    static void deleteTreeQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Best effort.
                }
            });
        } catch (IOException ignored) {
            // Best effort.
        }
    }
}
