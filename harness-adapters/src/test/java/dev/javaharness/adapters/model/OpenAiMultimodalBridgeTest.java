package dev.javaharness.adapters.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelMessage;
import dev.javaharness.spi.tool.ToolCall;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OpenAiMultimodalBridgeTest {
    @Test
    void toolBatchWithoutImagesEmitsNoSyntheticUserMessage() {
        List<ModelMessage> messages = List.of(
                new ModelMessage("user", "list files"),
                new ModelMessage("assistant", "", List.of(new ToolCall("c1", "list_directory", "{}")), null),
                new ModelMessage("tool", "App.java", List.of(), "c1"));

        var wire = OpenAiChatCompletionProvider.wireMessages(messages);
        assertEquals(3, wire.size());
        assertEquals("tool", wire.get(2).get("role"));
        assertEquals("App.java", wire.get(2).get("content"));
        assertEquals("c1", wire.get(2).get("tool_call_id"));
    }

    @Test
    void contiguousToolBatchWithImagesKeepsStringToolContentAndEmitsSingleSyntheticUserMessage() {
        var img1 = new ModelImage("s1.png", "image/png", "AAAA");
        var img2 = new ModelImage("s2.jpg", "image/jpeg", "BBBB");
        List<ModelMessage> messages = List.of(
                new ModelMessage("user", "observe two windows"),
                new ModelMessage(
                        "assistant",
                        "",
                        List.of(
                                new ToolCall("c1", "desktop_observe", "{}"),
                                new ToolCall("c2", "desktop_windows", "{}"),
                                new ToolCall("c3", "desktop_observe", "{}")),
                        null),
                new ModelMessage("tool", "window 1", List.of(), "c1", List.of(img1)),
                new ModelMessage("tool", "window list", List.of(), "c2", List.of()),
                new ModelMessage("tool", "window 2", List.of(), "c3", List.of(img2)));

        var wire = OpenAiChatCompletionProvider.wireMessages(messages);
        // user + assistant + 3 plain tool messages + 1 synthetic user bridge = 6
        assertEquals(6, wire.size());
        assertEquals("tool", wire.get(2).get("role"));
        assertInstanceOf(String.class, wire.get(2).get("content"));
        assertEquals("c1", wire.get(2).get("tool_call_id"));

        assertEquals("tool", wire.get(3).get("role"));
        assertInstanceOf(String.class, wire.get(3).get("content"));
        assertEquals("c2", wire.get(3).get("tool_call_id"));

        assertEquals("tool", wire.get(4).get("role"));
        assertInstanceOf(String.class, wire.get(4).get("content"));
        assertEquals("c3", wire.get(4).get("tool_call_id"));

        var bridge = wire.get(5);
        assertEquals("user", bridge.get("role"));
        @SuppressWarnings("unchecked")
        var parts = (List<Map<String, Object>>) bridge.get("content");
        assertEquals(3, parts.size());
        assertEquals("text", parts.get(0).get("type"));
        String label = (String) parts.get(0).get("text");
        assertTrue(label.contains("c1"));
        assertTrue(label.contains("c3"));
        assertEquals("image_url", parts.get(1).get("type"));
        assertEquals(Map.of("url", "data:image/png;base64,AAAA"), parts.get(1).get("image_url"));
        assertEquals("image_url", parts.get(2).get("type"));
        assertEquals(Map.of("url", "data:image/jpeg;base64,BBBB"), parts.get(2).get("image_url"));
    }

    @Test
    void strippedSnapshotImagesDoNotEmitSyntheticUserMessage() {
        var stripped = new ModelImage("s1.png", "image/png", "");
        List<ModelMessage> messages = List.of(
                new ModelMessage("user", "hi"),
                new ModelMessage("assistant", "", List.of(new ToolCall("c1", "desktop_observe", "{}")), null),
                new ModelMessage("tool", "obs", List.of(), "c1", List.of(stripped)));

        var wire = OpenAiChatCompletionProvider.wireMessages(messages);
        assertEquals(3, wire.size());
        assertEquals("tool", wire.get(2).get("role"));
        assertEquals("obs", wire.get(2).get("content"));
    }
}
