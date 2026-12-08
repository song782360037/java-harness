package dev.javaharness.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.javaharness.spi.desktop.ComputerUseBackend;
import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelMessage;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.model.TokenCounter;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MultimodalCoreTest {
    private static final TokenCounter CHAR_COUNTER = text -> text == null ? 0 : text.length();

    private static ModelImage img(String name, String mediaType, byte... bytes) {
        return new ModelImage(name, mediaType, Base64.getEncoder().encodeToString(bytes));
    }

    @Test
    void workspaceToolsResultSupportsLegacyTwoArgAndMultimodalThreeArg() {
        var plain = new WorkspaceTools.Result(true, "ok");
        assertTrue(plain.success());
        assertEquals("ok", plain.output());
        assertTrue(plain.images().isEmpty());

        var image = img("shot.png", "image/png", (byte) 1, (byte) 2, (byte) 3);
        var withImages = new WorkspaceTools.Result(true, "observed", List.of(image));
        assertEquals(List.of(image), withImages.images());
        assertThrows(
                UnsupportedOperationException.class, () -> withImages.images().add(image));

        var nullNormalized = new WorkspaceTools.Result(false, null, null);
        assertEquals("", nullNormalized.output());
        assertTrue(nullNormalized.images().isEmpty());
    }

    @Test
    void modelMessageAllowsToolImagesAndKeepsValidationStrict() {
        var image = img("shot.png", "image/png", (byte) 9);
        var user = new ModelMessage("user", "check screen");
        var assistant = new ModelMessage("assistant", "", List.of(new ToolCall("c1", "desktop_observe", "{}")), null);
        var tool = new ModelMessage("tool", "window ready", List.of(), "c1", List.of(image));

        assertEquals(1, tool.images().size());
        ModelMessage.validate(List.of(user, assistant, tool), true);

        assertThrows(
                IllegalArgumentException.class,
                () -> new ModelMessage("assistant", "nope", List.of(), null, List.of(image)));
        assertThrows(
                IllegalArgumentException.class,
                () -> ModelMessage.validate(
                        List.of(user, assistant, new ModelMessage("tool", "wrong", List.of(), "other", List.of(image))),
                        true));

        var budget = new TokenBudget(CHAR_COUNTER);
        var plainTool = new ModelMessage("tool", "window ready", List.of(), "c1", List.of());
        assertEquals(budget.message(plainTool) + TokenBudget.IMAGE_TOKENS, budget.message(tool));
    }

    @Test
    void slidingVisualWindowKeepsMostRecentImageStepsAndSkipsNonVisualSteps() {
        var userImg = img("user.png", "image/png", (byte) 0);
        var s1 = img("s1.png", "image/png", (byte) 1);
        var s2a = img("s2a.png", "image/png", (byte) 2);
        var s2b = img("s2b.png", "image/png", (byte) 3);
        var s3 = img("s3.png", "image/png", (byte) 4);

        var messages = new ArrayList<ModelMessage>();
        messages.add(new ModelMessage("user", "do gui work", List.of(), null, List.of(userImg)));
        // Visual step 1
        messages.add(new ModelMessage("assistant", "", List.of(new ToolCall("c1", "desktop_observe", "{}")), null));
        messages.add(new ModelMessage("tool", "obs1", List.of(), "c1", List.of(s1)));
        // Non-visual step
        messages.add(new ModelMessage("assistant", "", List.of(new ToolCall("c2", "desktop_click", "{}")), null));
        messages.add(new ModelMessage("tool", "clicked", List.of(), "c2", List.of()));
        // Visual step 2 (two parallel image-producing calls in one step)
        messages.add(new ModelMessage(
                "assistant",
                "",
                List.of(new ToolCall("c3a", "desktop_observe", "{}"), new ToolCall("c3b", "desktop_observe", "{}")),
                null));
        messages.add(new ModelMessage("tool", "obs2a", List.of(), "c3a", List.of(s2a)));
        messages.add(new ModelMessage("tool", "obs2b", List.of(), "c3b", List.of(s2b)));
        // Non-visual step
        messages.add(new ModelMessage("assistant", "", List.of(new ToolCall("c4", "desktop_type", "{}")), null));
        messages.add(new ModelMessage("tool", "typed", List.of(), "c4", List.of()));
        // Visual step 3
        messages.add(new ModelMessage("assistant", "", List.of(new ToolCall("c5", "desktop_observe", "{}")), null));
        messages.add(new ModelMessage("tool", "obs3", List.of(), "c5", List.of(s3)));

        AgentLoopRunner.pruneToolImages(messages, 1, 2);

        // User image is untouched.
        assertEquals(List.of(userImg), messages.get(0).images());
        // Visual step 1 is pruned.
        assertTrue(messages.get(2).images().isEmpty());
        assertTrue(messages.get(2).content().contains(AgentLoopRunner.OMITTED_IMAGE_NOTICE));
        // Non-visual steps untouched.
        assertEquals("clicked", messages.get(4).content());
        assertEquals("typed", messages.get(9).content());
        // Visual step 2 (both parallel results) and step 3 kept intact.
        assertEquals(List.of(s2a), messages.get(6).images());
        assertEquals(List.of(s2b), messages.get(7).images());
        assertEquals(List.of(s3), messages.get(11).images());

        // Pruning again does not duplicate the notice.
        String prunedOnce = messages.get(2).content();
        AgentLoopRunner.pruneToolImages(messages, 1, 2);
        assertEquals(prunedOnce, messages.get(2).content());

        // History stripping removes remaining tool images and appends placeholders.
        AgentLoopRunner.stripToolImagesForHistory(messages);
        assertTrue(messages.get(6).images().isEmpty());
        assertTrue(messages.get(6).content().contains("含 1 张图片"));
        assertTrue(messages.get(11).images().isEmpty());
        assertTrue(messages.get(11).content().contains("含 1 张图片"));
    }

    @Test
    void fingerprintDistinguishesChangedScreenshotsButDetectsIdenticalRepeats() {
        var call = new ToolCall("c1", "desktop_observe", "{\"windowId\":\"w1\"}");
        var shotA =
                new WorkspaceTools.Result(true, "same text", List.of(img("a.png", "image/png", (byte) 1, (byte) 2)));
        var shotASame =
                new WorkspaceTools.Result(true, "same text", List.of(img("b.png", "image/png", (byte) 1, (byte) 2)));
        var shotB =
                new WorkspaceTools.Result(true, "same text", List.of(img("a.png", "image/png", (byte) 1, (byte) 3)));
        var shotJpeg =
                new WorkspaceTools.Result(true, "same text", List.of(img("a.jpg", "image/jpeg", (byte) 1, (byte) 2)));
        var noImg = new WorkspaceTools.Result(true, "same text", List.of());

        assertEquals(ToolOutputs.fingerprint(call, shotA), ToolOutputs.fingerprint(call, shotASame));
        assertNotEquals(ToolOutputs.fingerprint(call, shotA), ToolOutputs.fingerprint(call, shotB));
        assertNotEquals(ToolOutputs.fingerprint(call, shotA), ToolOutputs.fingerprint(call, shotJpeg));
        assertNotEquals(ToolOutputs.fingerprint(call, shotA), ToolOutputs.fingerprint(call, noImg));
    }

    @Test
    void contextCompactorRendersImageCountsWithoutBinaryPayloads() {
        String secretBase64 = Base64.getEncoder().encodeToString("RAW_BINARY_SCREENSHOT_BYTES".getBytes());
        var image = new ModelImage("screen.png", "image/png", secretBase64);
        List<ModelMessage> turn = List.of(
                new ModelMessage("user", "look at this", List.of(), null, List.of(image)),
                new ModelMessage("assistant", "", List.of(new ToolCall("c1", "desktop_observe", "{}")), null),
                new ModelMessage("tool", "window ok", List.of(), "c1", List.of(image, image)),
                new ModelMessage("assistant", "done"));

        String rendered = ContextCompactor.render(1, turn);
        assertTrue(rendered.contains("[含 1 张图片]"));
        assertTrue(rendered.contains("[含 2 张图片]"));
        assertFalse(rendered.contains(secretBase64));
    }

    @Test
    void desktopSubagentIsOnlyAdvertisedAndScopedWhenDesktopToolsExist() {
        WorkspaceTools codeOnly = stubTools("read_file", "propose_file_change", "propose_command", "load_skill");
        WorkspaceTools withDesktop = stubTools(
                "read_file",
                "propose_file_change",
                "propose_command",
                "load_skill",
                "read_plugin_resource",
                "p_ext_tool",
                "desktop_windows",
                "desktop_observe",
                "desktop_click");

        assertFalse(Subagents.hasDesktopTools(codeOnly));
        assertTrue(Subagents.hasDesktopTools(withDesktop));

        assertEquals(Subagents.DEFINITION, Subagents.definition(false));
        @SuppressWarnings("unchecked")
        var propertiesNoDesktop =
                (Map<String, Object>) Subagents.definition(false).parameters().get("properties");
        @SuppressWarnings("unchecked")
        var agentNoDesktop = (Map<String, Object>) propertiesNoDesktop.get("agent");
        assertEquals(List.of("explore", "general"), agentNoDesktop.get("enum"));

        @SuppressWarnings("unchecked")
        var propertiesDesktop =
                (Map<String, Object>) Subagents.definition(true).parameters().get("properties");
        @SuppressWarnings("unchecked")
        var agentDesktop = (Map<String, Object>) propertiesDesktop.get("agent");
        assertEquals(List.of("explore", "general", "desktop"), agentDesktop.get("enum"));

        String desktopArgs = "{\"agent\":\"desktop\",\"description\":\"点击按钮\",\"prompt\":\"打开设置\"}";
        assertThrows(IllegalArgumentException.class, () -> Subagents.parse(desktopArgs, false));
        var parsed = Subagents.parse(desktopArgs, true);
        assertEquals("desktop", parsed.agent());

        List<String> desktopToolNames = Subagents.tools(withDesktop, Subagents.DESKTOP).definitions().stream()
                .map(ToolDefinition::name)
                .toList();
        assertEquals(
                List.of("load_skill", "read_plugin_resource", "desktop_windows", "desktop_observe", "desktop_click"),
                desktopToolNames);

        List<String> exploreToolNames = Subagents.tools(withDesktop, Subagents.EXPLORE).definitions().stream()
                .map(ToolDefinition::name)
                .toList();
        assertTrue(exploreToolNames.contains("read_file"));
        assertTrue(exploreToolNames.stream().noneMatch(name -> name.startsWith("desktop_")));

        String desktopInstructions = AgentInstructions.forSubagent(Subagents.DESKTOP);
        assertTrue(desktopInstructions.contains("委派的子智能体"));
        assertTrue(desktopInstructions.contains("desktop_observe"));
        assertTrue(desktopInstructions.contains("elementToken"));
        assertTrue(desktopInstructions.contains("BACKGROUND"));
        assertTrue(desktopInstructions.contains("stale_element_token"));
    }

    @Test
    void computerUseBackendRecordsNormalizeNullFieldsCleanly() {
        var health = new ComputerUseBackend.Health(false, null, null, null, false, false, null, null);
        assertEquals("", health.os());
        assertEquals("", health.sessionType());
        assertEquals("", health.driverVersion());
        assertEquals("", health.message());
        assertTrue(health.hints().isEmpty());

        var window = new ComputerUseBackend.WindowInfo(null, null, null, null, 0, 0, 800, 600, true, false);
        assertEquals("", window.windowId());
        assertEquals("", window.appName());
        assertEquals("", window.processName());
        assertEquals("", window.title());

        var observation = new ComputerUseBackend.Observation(null, null, null, null, 1920, 1080, 1280, 720, null, null);
        assertEquals("", observation.snapshotId());
        assertEquals("", observation.accessibilityTree());
        assertEquals(ComputerUseBackend.DeliveryMode.BACKGROUND, ComputerUseBackend.DeliveryMode.valueOf("BACKGROUND"));
    }

    private static WorkspaceTools stubTools(String... names) {
        var defs = java.util.Arrays.stream(names)
                .map(name -> new ToolDefinition(name, name, Map.of("type", "object")))
                .toList();
        return new WorkspaceTools() {
            @Override
            public String workspace() {
                return "/tmp";
            }

            @Override
            public List<ToolDefinition> definitions() {
                return defs;
            }

            @Override
            public Result execute(ToolCall call, ModelProvider.Cancellation cancellation) {
                return new Result(true, "ok");
            }
        };
    }
}
