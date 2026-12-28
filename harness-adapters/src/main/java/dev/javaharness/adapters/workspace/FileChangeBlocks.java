package dev.javaharness.adapters.workspace;

import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.workspace.FileChange;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** 服务端根据原提案确定可独立选择的行块；客户端只提交块序号，不提供替换文本。 */
public final class FileChangeBlocks {
    /** 下标从 0 开始，结束位置不包含在块内。 */
    public record Block(int oldStart, int oldEnd, int newStart, int newEnd) {}

    record Selection(String content, String states) {}

    private FileChangeBlocks() {}

    /** 保留每行原始换行符；空文件和末尾换行不产生虚拟空行。 */
    private static String[] lines(String text) {
        return text.isEmpty() ? new String[0] : text.split("(?<=\n)");
    }

    /** 只在原提案范围内做有界最长公共子序列匹配，超限的文件仍可整份审核。 */
    public static List<Block> split(FileChange change) {
        if (!"replace".equals(change.operation())) return List.of();
        String before = change.beforeContent();
        String proposed = change.proposedContent() == null ? change.afterContent() : change.proposedContent();
        if (before.lines().limit(20_001).count() > 20_000
                || proposed.lines().limit(20_001).count() > 20_000) return List.of();
        String[] oldLines = lines(before);
        String[] newLines = lines(proposed);
        int start = 0, end = oldLines.length, nextEnd = newLines.length;
        while (start < end && start < nextEnd && oldLines[start].equals(newLines[start])) start++;
        while (end > start && nextEnd > start && oldLines[end - 1].equals(newLines[nextEnd - 1])) {
            end--;
            nextEnd--;
        }
        int n = end - start, m = nextEnd - start;
        if (n == 0 || m == 0 || (long) n * m > 1_000_000) return List.of();
        int[][] lengths = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--)
            for (int j = m - 1; j >= 0; j--)
                lengths[i][j] = oldLines[start + i].equals(newLines[start + j])
                        ? lengths[i + 1][j + 1] + 1
                        : Math.max(lengths[i + 1][j], lengths[i][j + 1]);
        List<Block> blocks = new ArrayList<>();
        int i = 0, j = 0;
        while (i < n || j < m) {
            if (i < n && j < m && oldLines[start + i].equals(newLines[start + j])) {
                i++;
                j++;
                continue;
            }
            int from = i, to = j;
            while (i < n || j < m) {
                if (i < n && j < m && oldLines[start + i].equals(newLines[start + j])) break;
                if (j == m || (i < n && lengths[i + 1][j] >= lengths[i][j + 1])) i++;
                else j++;
            }
            blocks.add(new Block(start + from, start + i, start + to, start + j));
        }
        return blocks.size() < 2 ? List.of() : blocks;
    }

    /** A 已应用、R 已拒绝、U 已撤销。撤销只允许移除已应用块，不能复活被拒绝的块。 */
    static Selection select(FileChange change, List<Integer> selected, boolean undo) {
        List<Block> blocks = split(change);
        if (blocks.isEmpty() || selected == null || selected.isEmpty() || selected.size() > blocks.size())
            throw new HarnessException("INVALID", "请选择有效的修改块");
        String previous = change.blockStates().isEmpty() ? "A".repeat(blocks.size()) : change.blockStates();
        if (previous.length() != blocks.size()) throw new HarnessException("CONFLICT", "修改块已变化，请刷新记录");
        var unique = new HashSet<Integer>();
        for (Integer index : selected) {
            if (index == null
                    || index < 0
                    || index >= blocks.size()
                    || !unique.add(index)
                    || previous.charAt(index) != 'A') throw new HarnessException("INVALID", "修改块不可用或重复");
        }
        String[] before = lines(change.beforeContent());
        String[] after = lines(change.proposedContent() == null ? change.afterContent() : change.proposedContent());
        StringBuilder content = new StringBuilder();
        StringBuilder states = new StringBuilder();
        int cursor = 0;
        for (int i = 0; i < blocks.size(); i++) {
            Block block = blocks.get(i);
            char state = undo ? (unique.contains(i) ? 'U' : previous.charAt(i)) : (unique.contains(i) ? 'A' : 'R');
            states.append(state);
            for (; cursor < block.oldStart(); cursor++) content.append(before[cursor]);
            if (state == 'A') {
                for (int j = block.newStart(); j < block.newEnd(); j++) content.append(after[j]);
                cursor = block.oldEnd();
            }
        }
        for (; cursor < before.length; cursor++) content.append(before[cursor]);
        return new Selection(content.toString(), states.toString());
    }
}
