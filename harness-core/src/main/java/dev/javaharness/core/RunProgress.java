package dev.javaharness.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Run-local, bounded window of completed batches, including alternating cycles. */
final class RunProgress {
    private final List<Set<String>> recent = new ArrayList<>();
    private int failures;

    /** A successful batch clears the failure streak. Detect three complete two- or three-step cycles. */
    String observe(Set<String> batch, boolean success) {
        failures = success ? 0 : failures + 1;
        if (failures >= 4) return "连续四轮工具均未成功";
        recent.add(Set.copyOf(batch));
        if (recent.size() > 9) recent.removeFirst();
        int size = recent.size();
        for (int period = 2; period <= 3 && size >= 3 * period; period++) {
            if (recent.subList(size - 3 * period, size - period).equals(recent.subList(size - 2 * period, size)))
                return "检测到交替重复的工具调用";
        }
        return "";
    }

    /** Prompt for a changed approach before the hard recovery bound. */
    String guidance() {
        return failures >= 2 ? "\n最近多轮工具均未成功。检查错误和前提，换用可行方案或说明阻塞；不得重试被拒绝的操作。" : "";
    }
}
