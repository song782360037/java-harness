package dev.javaharness.adapters.desktop;

import dev.javaharness.spi.desktop.ComputerUseBackend.WindowInfo;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 桌面应用与窗口名称匹配器：
 * 支持按窗口 ID、应用名、进程名（自动剥离 .exe/.app/.lnk 及目录路径）、窗口标题与常见中英文别名匹配，
 * 用于在 {@code desktop_app} 执行 {@code launch}/{@code focus}/{@code close}/{@code kill} 时准确复用已有实例。
 */
final class DesktopAppMatcher {
    private static final List<List<String>> SYMMETRIC_ALIASES = List.of(
            List.of("微信", "wechat", "weixin"),
            List.of("企业微信", "企微", "wxwork", "wecom"),
            List.of("飞书", "feishu", "lark"),
            List.of("钉钉", "dingtalk"),
            List.of("qq", "腾讯qq"),
            List.of("网易云音乐", "cloudmusic", "netease cloud music"),
            List.of("谷歌", "谷歌浏览器", "chrome", "google chrome"),
            List.of("edge", "msedge", "microsoft edge", "微软浏览器"),
            List.of("记事本", "notepad"),
            List.of("计算器", "calculator", "calc"),
            List.of("资源管理器", "文件资源管理器", "explorer", "file explorer"),
            List.of("vs code", "vscode", "visual studio code", "code"));

    /** 仅单向展开的泛化类别词（例如「浏览器」可匹配 Edge/Chrome，但指定 Chrome 不会误匹配 Edge）。 */
    private static final Map<String, List<String>> GENERIC_EXPANSIONS = Map.of(
            "浏览器", List.of("msedge", "edge", "microsoft edge", "chrome", "google chrome"),
            "browser", List.of("msedge", "edge", "microsoft edge", "chrome", "google chrome"));

    private DesktopAppMatcher() {}

    /** 返回规范化查询词及其同义别名列表（原始规范词排首位）。 */
    static List<String> expandQuery(String rawTarget) {
        String rawNorm = normalize(rawTarget);
        String stripped = stripExecutable(rawNorm);
        if (stripped.isEmpty()) return List.of();
        var terms = new LinkedHashSet<String>();
        terms.add(stripped);
        if (!rawNorm.equals(stripped)) {
            terms.add(rawNorm);
        }
        String compact = stripped.replace(" ", "");
        if (!compact.isEmpty() && !compact.equals(stripped)) {
            terms.add(compact);
        }
        for (List<String> group : SYMMETRIC_ALIASES) {
            boolean hit = false;
            for (String member : group) {
                if (member.equals(stripped) || member.equals(rawNorm) || member.equals(compact)) {
                    hit = true;
                    break;
                }
            }
            if (hit) {
                terms.addAll(group);
            }
        }
        List<String> generic = GENERIC_EXPANSIONS.get(stripped);
        if (generic != null) {
            terms.addAll(generic);
        }
        return List.copyOf(new ArrayList<>(terms));
    }

    /** 从窗口集合中选出与 target 最匹配的窗口（无匹配时返回 null）。 */
    static WindowInfo findBestWindow(Collection<WindowInfo> windows, String target) {
        if (windows == null || windows.isEmpty() || target == null || target.isBlank()) return null;
        String rawTarget = target.strip();
        List<String> terms = expandQuery(rawTarget);
        WindowInfo best = null;
        int bestScore = 0;
        for (WindowInfo win : windows) {
            if (win == null) continue;
            int score =
                    scoreCandidate(rawTarget, terms, win.windowId(), win.appName(), win.processName(), win.title(), "");
            if (score <= 0) continue;
            if (best == null || isBetterWindow(win, score, best, bestScore)) {
                best = win;
                bestScore = score;
            }
        }
        return best;
    }

    /** 计算候选窗口/应用与查询词的匹配得分（0 表示不匹配，数值越大越精确）。 */
    static int scoreCandidate(
            String rawTarget,
            List<String> terms,
            String windowId,
            String appName,
            String processName,
            String title,
            String launchPath) {
        if (rawTarget == null || rawTarget.isBlank()) return 0;
        String cleanTarget = rawTarget.strip();
        if (windowId != null && !windowId.isBlank() && windowId.strip().equalsIgnoreCase(cleanTarget)) {
            return 1000;
        }
        if (terms == null || terms.isEmpty()) return 0;
        String primary = terms.getFirst();

        String appNorm = stripExecutable(normalize(appName));
        String procNorm = stripExecutable(normalize(processName));
        String launchBase = stripExecutable(basename(normalize(launchPath)));
        String titleNorm = normalize(title);

        int best = 0;
        for (String term : terms) {
            if (term.isEmpty()) continue;
            int bonus = term.equals(primary) ? 10 : 0;
            best = maxPositive(best, matchField(appNorm, term, 500, 300, 250), bonus);
            best = maxPositive(best, matchField(procNorm, term, 500, 300, 250), bonus);
            best = maxPositive(best, matchField(launchBase, term, 480, 280, 230), bonus);
            best = maxPositive(best, matchField(titleNorm, term, 200, 150, 100), bonus);
        }
        return best;
    }

    private static int maxPositive(int currentBest, int rawScore, int bonus) {
        return rawScore > 0 ? Math.max(currentBest, rawScore + bonus) : currentBest;
    }

    private static boolean isBetterWindow(WindowInfo candidate, int score, WindowInfo current, int currentScore) {
        if (score != currentScore) return score > currentScore;
        if (candidate.minimized() != current.minimized()) return !candidate.minimized();
        if (candidate.focused() != current.focused()) return candidate.focused();
        long candArea = Math.max(0L, candidate.width()) * Math.max(0L, candidate.height());
        long currArea = Math.max(0L, current.width()) * Math.max(0L, current.height());
        return candArea > currArea;
    }

    private static int matchField(String haystack, String needle, int exactScore, int boundaryScore, int subScore) {
        if (haystack.isEmpty() || needle.isEmpty()) return 0;
        // Guard against personal 微信 falsely matching 企业微信 when searching for 微信.
        if (needle.equals("微信") && haystack.contains("企业微信")) {
            return 0;
        }
        if (haystack.equals(needle)) return exactScore;
        if (containsCjk(needle)) {
            return haystack.contains(needle) ? boundaryScore : 0;
        }
        if (matchesAsciiWordBoundary(haystack, needle)) {
            return boundaryScore;
        }
        if (needle.length() >= 5 && haystack.contains(needle)) {
            return subScore;
        }
        return 0;
    }

    private static boolean matchesAsciiWordBoundary(String haystack, String needle) {
        int idx = haystack.indexOf(needle);
        while (idx >= 0) {
            boolean startOk = idx == 0 || !isAsciiAlphaNum(haystack.charAt(idx - 1));
            int end = idx + needle.length();
            boolean endOk = end == haystack.length() || !isAsciiAlphaNum(haystack.charAt(end));
            if (startOk && endOk) return true;
            idx = haystack.indexOf(needle, idx + 1);
        }
        return false;
    }

    private static boolean containsCjk(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    private static boolean isAsciiAlphaNum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    static String normalize(String raw) {
        return raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
    }

    static String basename(String pathOrCmd) {
        if (pathOrCmd == null || pathOrCmd.isBlank()) return "";
        String value = pathOrCmd.strip();
        if (value.startsWith("\"")) {
            int endQuote = value.indexOf('"', 1);
            if (endQuote > 1) value = value.substring(1, endQuote);
        } else {
            int exeIdx = value.indexOf(".exe ");
            if (exeIdx > 0) value = value.substring(0, exeIdx + 4);
        }
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        return slash >= 0 ? value.substring(slash + 1).strip() : value.strip();
    }

    static String stripExecutable(String raw) {
        String value = basename(normalize(raw));
        if (value.endsWith(".exe")) value = value.substring(0, value.length() - 4);
        else if (value.endsWith(".app")) value = value.substring(0, value.length() - 4);
        else if (value.endsWith(".lnk")) value = value.substring(0, value.length() - 4);
        return value.strip();
    }
}
