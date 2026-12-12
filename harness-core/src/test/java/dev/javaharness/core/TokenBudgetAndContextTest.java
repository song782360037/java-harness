package dev.javaharness.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelMessage;
import dev.javaharness.spi.model.TokenCounter;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.session.SessionStore.CompactedHistory;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TokenBudgetAndContextTest {
    private static final TokenCounter CHAR_COUNTER = text -> text == null ? 0 : text.length();

    @Test
    void projectedContextKeepsPairedRecentCallsAndTaskEvidence() {
        var messages = new java.util.ArrayList<ModelMessage>();
        messages.add(new ModelMessage("user", "old"));
        messages.add(new ModelMessage("assistant", "history"));
        messages.add(new ModelMessage("user", "goal"));
        for (int index = 0; index < 18; index++) {
            var call = new ToolCall("id" + index, index == 0 ? "propose_file_change" : "read_file", "{}");
            messages.add(new ModelMessage("assistant", "", List.of(call), null));
            messages.add(new ModelMessage(
                    "tool", index == 0 ? "已写入 A.java" : "row" + index + "x".repeat(240), List.of(), call.id()));
        }
        var budget = new TokenBudget(CHAR_COUNTER);
        var view = WorkingContext.fit(messages, 2, budget, 1600, true);
        ModelMessage.validate(view.messages(), true);
        assertEquals(1, view.dropped());
        assertTrue(budget.messages(view.messages()) <= 1600);
        assertTrue(view.messages().getFirst().content().endsWith("goal"));
        assertTrue(view.messages().getFirst().content().contains("已写入 A.java"));
        assertEquals(messages.getLast(), view.messages().getLast());
        assertEquals(39, messages.size());
    }

    @Test
    void latestObservationWinsOverOldCallsAndOptionalSummary() {
        var budget = new TokenBudget(CHAR_COUNTER);
        var user = new ModelMessage("user", "goal");
        var recent = new ModelMessage("assistant", "", List.of(new ToolCall("b", "observe", "{}")), null);
        var image = new ModelMessage(
                "tool", "{}", List.of(), "b", List.of(new ModelImage("shot.png", "image/png", "AA==")));
        var required = List.of(user, recent, image);
        var input = List.of(
                user,
                new ModelMessage("assistant", "", List.of(new ToolCall("a", "read_file", "{}")), null),
                new ModelMessage("tool", "x".repeat(5000), List.of(), "a"),
                recent,
                image);
        assertEquals(
                required,
                WorkingContext.fit(input, 0, budget, budget.messages(required) + 1, true)
                        .messages());
    }

    @Test
    void tokenBudgetCountsMessagesToolsAndImagesConservatively() {
        var budget = new TokenBudget(CHAR_COUNTER);
        var plain = new ModelMessage("user", "hello");
        var withImage = new ModelMessage(
                "user", "hello", List.of(), null, List.of(new ModelImage("shot.png", "image/png", "AA==")));
        var withToolCall = new ModelMessage(
                "assistant", "", List.of(new ToolCall("call-1", "read_file", "{\"path\":\"README.md\"}")), null);
        var toolDef = new ToolDefinition(
                "read_file",
                "Read a file",
                Map.of("type", "object", "properties", Map.of("path", Map.of("type", "string"))));

        assertEquals(budget.message(plain) + TokenBudget.IMAGE_TOKENS, budget.message(withImage));
        assertTrue(budget.message(withToolCall) > budget.message(plain));
        assertTrue(budget.tools(List.of(toolDef)) > 0);
        assertEquals(64, TokenBudget.safety(100));
        assertEquals(100, TokenBudget.safety(1000));
    }

    @Test
    void conversationContextFiltersIneligibleRunsAndKeepsNewestSuffix() {
        var ctx = new ConversationContext(CHAR_COUNTER, 300);
        Run current = run("r-cur", "s1", "current question", RunStatus.RUNNING, "openai-compatible", "", "/ws/a");
        List<Run> history = List.of(
                run("r-other-session", "s2", "other", RunStatus.COMPLETED, "openai-compatible", "ans", "/ws/a"),
                run("r-failed", "s1", "failed", RunStatus.FAILED, "openai-compatible", "err", "/ws/a"),
                run("r-sim", "s1", "sim", RunStatus.COMPLETED, "simulated", "sim", "/ws/a"),
                run("r-other-ws", "s1", "other ws", RunStatus.COMPLETED, "openai-compatible", "ans", "/ws/b"),
                run("r-blank", "s1", "blank", RunStatus.COMPLETED, "openai-compatible", "   ", "/ws/a"),
                run("r-old", "s1", "p".repeat(120), RunStatus.COMPLETED, "openai-compatible", "a".repeat(120), "/ws/a"),
                run(
                        "r-recent",
                        "s1",
                        "recent prompt",
                        RunStatus.COMPLETED,
                        "openai-compatible",
                        "recent answer",
                        "/ws/a"));

        var req = ctx.build(current, history);
        assertEquals(5, req.context().excludedTurns());
        assertEquals(1, req.context().droppedTurns());
        assertEquals(1, req.context().includedTurns());
        assertEquals(3, req.messages().size());
        assertEquals("recent prompt", req.messages().get(0).content());
        assertEquals("recent answer", req.messages().get(1).content());
        assertEquals("current question", req.messages().get(2).content());
    }

    @Test
    void conversationContextCompactsRetiredTurnsAndReusesStoredSummary() throws Exception {
        var ctx = new ConversationContext(CHAR_COUNTER, 800);
        Run current = run("r-cur", "s1", "now what?", RunStatus.RUNNING, "openai-compatible", "", "/ws/a");
        List<Run> history = List.of(
                run(
                        "r1",
                        "s1",
                        "turn1 " + "x".repeat(220),
                        RunStatus.COMPLETED,
                        "openai-compatible",
                        "ans1 " + "y".repeat(220),
                        "/ws/a"),
                run(
                        "r2",
                        "s1",
                        "turn2 " + "x".repeat(220),
                        RunStatus.COMPLETED,
                        "openai-compatible",
                        "ans2 " + "y".repeat(220),
                        "/ws/a"),
                run("r3", "s1", "turn3 short", RunStatus.COMPLETED, "openai-compatible", "ans3 short", "/ws/a"));

        var h = ctx.history(
                current,
                history,
                r -> List.of(new ModelMessage("user", r.prompt()), new ModelMessage("assistant", r.output())));
        var calls = new AtomicInteger();
        var compacted = ctx.build(h, null, (prev, turns, maxTokens) -> {
            calls.incrementAndGet();
            assertNull(prev);
            assertEquals(2, turns.size());
            return "总结：完成了前两轮排查。";
        });

        assertEquals(1, calls.get());
        assertNotNull(compacted.updated());
        assertEquals("r2", compacted.updated().throughRunId());
        assertTrue(compacted.request().messages().getFirst().content().contains("<earlier_conversation_summary>"));
        assertTrue(compacted.request().messages().getFirst().content().contains("总结：完成了前两轮排查。"));

        CompactedHistory stored = compacted.updated();
        var reused = ctx.build(h, stored, (prev, turns, maxTokens) -> {
            calls.incrementAndGet();
            return "should not run";
        });
        assertEquals(1, calls.get());
        assertNull(reused.updated());
        assertTrue(reused.request().messages().getFirst().content().contains("总结：完成了前两轮排查。"));
    }

    @Test
    void conversationContextFallsBackToTruncationWhenCompactionReturnsBlank() throws Exception {
        var ctx = new ConversationContext(CHAR_COUNTER, 600);
        Run current = run("r-cur", "s1", "now", RunStatus.RUNNING, "openai-compatible", "", "");
        List<Run> history = List.of(
                run("r1", "s1", "a".repeat(300), RunStatus.COMPLETED, "openai-compatible", "b".repeat(300), ""),
                run("r2", "s1", "keep me", RunStatus.COMPLETED, "openai-compatible", "kept ans", ""));
        var h = ctx.history(
                current,
                history,
                r -> List.of(new ModelMessage("user", r.prompt()), new ModelMessage("assistant", r.output())));

        var res = ctx.build(h, null, (prev, turns, maxTokens) -> "   ");
        assertNull(res.updated());
        assertEquals(1, res.request().context().includedTurns());
        assertEquals("keep me", res.request().messages().getFirst().content());
    }

    @Test
    void conversationContextRejectsOversizedCurrentPrompt() {
        var ctx = new ConversationContext(CHAR_COUNTER, 256);
        Run current = run("r-cur", "s1", "x".repeat(400), RunStatus.RUNNING, "openai-compatible", "", "");
        assertThrows(IllegalArgumentException.class, () -> ctx.build(current, List.of()));
    }

    private static Run run(
            String id,
            String sessionId,
            String prompt,
            RunStatus status,
            String provider,
            String output,
            String workspace) {
        return new Run(
                id,
                sessionId,
                "req-" + id,
                prompt,
                "NORMAL",
                status,
                output,
                "",
                Instant.EPOCH,
                provider,
                "gpt",
                null,
                workspace);
    }
}
