package dev.javaharness.adapters.desktop;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.desktop.ComputerUseBackend.DeliveryMode;
import dev.javaharness.spi.desktop.ComputerUseBackend.Health;
import dev.javaharness.spi.desktop.ComputerUseBackend.Observation;
import dev.javaharness.spi.desktop.ComputerUseBackend.WindowInfo;
import dev.javaharness.spi.model.ModelProvider;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CuaDriverBackendTest {
    private static final String JAVA = Path.of(
                    System.getProperty("java.home"),
                    "bin",
                    System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java")
            .toString();

    @TempDir
    Path tempDir;

    private List<String> mockCommand(Path stateFile) {
        return List.of(
                JAVA,
                "-cp",
                System.getProperty("java.class.path"),
                MockCuaDriverServer.class.getName(),
                stateFile.toString());
    }

    private List<String> mock0733Command(Path stateFile) {
        return List.of(
                JAVA,
                "-cp",
                System.getProperty("java.class.path"),
                MockCuaDriver0733Server.class.getName(),
                stateFile.toString());
    }

    @Test
    void reusesSingleProcessWithoutRepeatedListToolsAndDownscalesScreenshots() throws Exception {
        Path stateFile = tempDir.resolve("state.log");
        try (var backend = new CuaDriverBackend(
                () -> mockCommand(stateFile), () -> "0.27.0", Duration.ofSeconds(5), "Windows 11", Map.of())) {
            List<WindowInfo> windows = backend.listWindows(ModelProvider.Cancellation.NONE);
            assertEquals(1, windows.size());
            assertEquals("win-42", windows.getFirst().windowId());
            assertEquals("Notepad", windows.getFirst().appName());

            Observation obs = backend.observe("win-42", true, true, 640, ModelProvider.Cancellation.NONE);
            assertEquals("snap-1", obs.snapshotId());
            assertEquals("Notepad", obs.appName());
            assertEquals(1920, obs.logicalWidth());
            assertEquals(960, obs.logicalHeight());
            assertEquals(640, obs.imageWidth());
            assertEquals(320, obs.imageHeight());
            assertNotNull(obs.screenshot());
            assertFalse(obs.screenshot().data().isEmpty());
            assertTrue(obs.accessibilityTree().contains("btn_save"));

            String clickOut = backend.click(
                    "win-42", "btn_save", 120, 80, "left", 1, DeliveryMode.BACKGROUND, ModelProvider.Cancellation.NONE);
            assertTrue(clickOut.contains("clicked:btn_save:background"), clickOut);

            String typeOut = backend.typeText(
                    "win-42", "input_body", "hello", true, DeliveryMode.BACKGROUND, ModelProvider.Cancellation.NONE);
            assertTrue(typeOut.contains("typed:hello:clear=true"), typeOut);

            String keyOut = backend.pressKey(
                    "win-42", List.of("Ctrl", "S"), DeliveryMode.BACKGROUND, ModelProvider.Cancellation.NONE);
            assertTrue(keyOut.contains("keys:Ctrl+S"), keyOut);

            String scrollOut = backend.scrollOrDrag(
                    "win-42", 100, 200, 0, -120, false, DeliveryMode.BACKGROUND, ModelProvider.Cancellation.NONE);
            assertTrue(scrollOut.contains("scrolled:100,200,0,-120"), scrollOut);

            String dragOut = backend.scrollOrDrag(
                    "win-42", 10, 20, 30, 40, true, DeliveryMode.BACKGROUND, ModelProvider.Cancellation.NONE);
            assertTrue(dragOut.contains("dragged:10,20->40,60"), dragOut);

            String appOut = backend.manageApp("launch", "Calculator", ModelProvider.Cancellation.NONE);
            assertTrue(appOut.contains("launched:Calculator"), appOut);

            List<String> logLines = Files.readAllLines(stateFile);
            long startCount =
                    logLines.stream().filter(l -> l.startsWith("START:")).count();
            long listToolsCount =
                    logLines.stream().filter(l -> l.equals("LIST_TOOLS")).count();
            assertEquals(1, startCount);
            assertEquals(1, listToolsCount);
        }
    }

    @Test
    void timeoutKillsHungDriverAndAutomaticallyRestartsOnNextCall() throws Exception {
        Path stateFile = tempDir.resolve("timeout.log");
        try (var backend = new CuaDriverBackend(
                () -> mockCommand(stateFile), () -> "0.27.0", Duration.ofMillis(700), "Windows 11", Map.of())) {
            assertEquals(1, backend.listWindows(ModelProvider.Cancellation.NONE).size());

            HarnessException timeoutError = assertThrows(
                    HarnessException.class,
                    () -> backend.click(
                            "win-42",
                            "HANG_ME",
                            null,
                            null,
                            "left",
                            1,
                            DeliveryMode.BACKGROUND,
                            ModelProvider.Cancellation.NONE));
            assertTrue(timeoutError.getMessage().contains("超时"), timeoutError.getMessage());

            // Next call transparently restarts a fresh cua-driver process and succeeds.
            assertEquals(1, backend.listWindows(ModelProvider.Cancellation.NONE).size());

            List<String> starts = Files.readAllLines(stateFile).stream()
                    .filter(l -> l.startsWith("START:"))
                    .toList();
            assertEquals(2, starts.size());
            long firstPid = Long.parseLong(starts.getFirst().substring("START:".length()));
            assertFalse(ProcessHandle.of(firstPid).map(ProcessHandle::isAlive).orElse(false));
        }
    }

    @Test
    void translatesCommonDriverErrorsCleanly() throws Exception {
        Path stateFile = tempDir.resolve("errors.log");
        try (var backend = new CuaDriverBackend(
                () -> mockCommand(stateFile), () -> "0.27.0", Duration.ofSeconds(5), "Windows 11", Map.of())) {
            HarnessException stale = assertThrows(
                    HarnessException.class,
                    () -> backend.click(
                            "win-42",
                            "ERR_STALE",
                            null,
                            null,
                            "left",
                            1,
                            DeliveryMode.BACKGROUND,
                            ModelProvider.Cancellation.NONE));
            assertTrue(stale.getMessage().contains("stale_element_token"));
            assertTrue(stale.getMessage().contains("desktop_observe"));

            HarnessException ax = assertThrows(
                    HarnessException.class,
                    () -> backend.click(
                            "win-42",
                            "ERR_AX",
                            null,
                            null,
                            "left",
                            1,
                            DeliveryMode.BACKGROUND,
                            ModelProvider.Cancellation.NONE));
            assertTrue(ax.getMessage().contains("ax_window_unresolved"));

            HarnessException uac = assertThrows(
                    HarnessException.class,
                    () -> backend.click(
                            "win-42",
                            "ERR_UAC",
                            null,
                            null,
                            "left",
                            1,
                            DeliveryMode.BACKGROUND,
                            ModelProvider.Cancellation.NONE));
            assertTrue(uac.getMessage().contains("UAC"));

            HarnessException locked = assertThrows(
                    HarnessException.class,
                    () -> backend.click(
                            "win-42",
                            "ERR_LOCKED",
                            null,
                            null,
                            "left",
                            1,
                            DeliveryMode.BACKGROUND,
                            ModelProvider.Cancellation.NONE));
            assertTrue(locked.getMessage().contains("锁屏"));
        }
    }

    @Test
    void crossPlatformHealthReportsOsSessionTypeAndPlatformHints() throws Exception {
        try (var waylandMissing = new CuaDriverBackend(
                List::of, () -> "", Duration.ofSeconds(3), "Linux", Map.of("XDG_SESSION_TYPE", "wayland"))) {
            Health health = waylandMissing.checkHealth(ModelProvider.Cancellation.NONE);
            assertFalse(health.available());
            assertEquals("linux", health.os());
            assertEquals("wayland", health.sessionType());
            assertTrue(health.hints().stream().anyMatch(h -> h.contains("Wayland") || h.contains("Portal")));
            assertTrue(health.hints().stream().anyMatch(h -> h.contains("AT-SPI2")));
        }

        try (var macMissing = new CuaDriverBackend(List::of, () -> "", Duration.ofSeconds(3), "Mac OS X", Map.of())) {
            Health health = macMissing.checkHealth(ModelProvider.Cancellation.NONE);
            assertEquals("macos", health.os());
            assertEquals("aqua", health.sessionType());
            assertTrue(health.hints().stream().anyMatch(h -> h.contains("辅助功能")));
            assertTrue(health.hints().stream().anyMatch(h -> h.contains("屏幕录制")));
        }

        Path stateFile = tempDir.resolve("health.log");
        try (var liveWindows = new CuaDriverBackend(
                () -> mockCommand(stateFile), () -> "0.27.0", Duration.ofSeconds(5), "Windows 11", Map.of())) {
            Health health = liveWindows.checkHealth(ModelProvider.Cancellation.NONE);
            assertTrue(health.available());
            assertEquals("windows", health.os());
            assertEquals("desktop", health.sessionType());
            assertEquals("0.27.0", health.driverVersion());
            assertTrue(health.accessibilityGranted());
            assertTrue(health.screenCaptureGranted());
            assertTrue(health.hints().stream().anyMatch(h -> h.contains("UAC")));
        }
    }

    @Test
    void cuaDriver0733ReuseBeforeLaunchBringToFrontPidAndActionRouting() throws Exception {
        Path stateFile = tempDir.resolve("cua-0733.log");
        try (var backend = new CuaDriverBackend(
                () -> mock0733Command(stateFile), () -> "0.73.3", Duration.ofSeconds(5), "Windows 11", Map.of())) {
            // 1. launch("微信") matches open WeChat window -> bring_to_front(pid=4200, window_id=900101), NOT launch_app!
            String reuseOpen = backend.manageApp("launch", "微信", ModelProvider.Cancellation.NONE);
            assertTrue(reuseOpen.contains("已复用并激活"), reuseOpen);
            assertTrue(reuseOpen.contains("900101"), reuseOpen);
            assertTrue(reuseOpen.contains("4200"), reuseOpen);

            // 2. launch("钉钉") not in list_windows (minimized to tray), but running in list_apps (pid=5500) ->
            // bring_to_front(pid=5500)!
            String reuseTray = backend.manageApp("launch", "钉钉", ModelProvider.Cancellation.NONE);
            assertTrue(reuseTray.contains("已复用并激活"), reuseTray);
            assertTrue(reuseTray.contains("5500"), reuseTray);

            // 3. launch("微信") with force_new (launch_new) calls launch_app directly!
            String forcedLaunch = backend.manageApp("launch_new", "微信", ModelProvider.Cancellation.NONE);
            assertTrue(forcedLaunch.contains("launch_app:name=微信"), forcedLaunch);

            // 4. launch("飞书") genuinely not running (installed in list_apps with running=false) -> launch_app with
            // launch_path!
            String coldLaunch = backend.manageApp("launch", "飞书", ModelProvider.Cancellation.NONE);
            assertTrue(coldLaunch.contains("launch_app:launch_path=C:\\Apps\\Feishu\\Feishu.exe"), coldLaunch);

            // 5. focus by window_id and by bilingual alias calls bring_to_front with integer pid + window_id.
            String focusById = backend.manageApp("focus", "900101", ModelProvider.Cancellation.NONE);
            assertTrue(focusById.contains("bring_to_front:pid=4200:wid=900101"), focusById);
            String focusByAlias = backend.manageApp("focus", "微信", ModelProvider.Cancellation.NONE);
            assertTrue(focusByAlias.contains("bring_to_front:pid=4200:wid=900101"), focusByAlias);
            // Guard: 微信 must NOT falsely match 企业微信 when focusing 企微!
            String focusWeCom = backend.manageApp("focus", "企微", ModelProvider.Cancellation.NONE);
            assertTrue(focusWeCom.contains("bring_to_front:pid=6100:wid=900202"), focusWeCom);

            // 6. get_window_state sends integer pid + integer window_id and reads tree_markdown + screenshot_width.
            Observation obs = backend.observe("900101", true, true, 640, ModelProvider.Cancellation.NONE);
            assertEquals("s0001", obs.snapshotId());
            assertEquals("WeChat", obs.appName());
            assertTrue(obs.accessibilityTree().contains("[1] Send"), obs.accessibilityTree());

            // 7. double_click, right_click, hotkey, press_key, type_text (strict schema!), scroll (direction+amount),
            // kill_app (pid).
            String dbl = backend.click(
                    "900101", null, 300, 400, "left", 2, DeliveryMode.BACKGROUND, ModelProvider.Cancellation.NONE);
            assertTrue(dbl.contains("double_click:pid=4200:wid=900101:300,400"), dbl);

            String rclk = backend.click(
                    "900101",
                    "s0001:1",
                    300,
                    400,
                    "right",
                    1,
                    DeliveryMode.BACKGROUND,
                    ModelProvider.Cancellation.NONE);
            assertTrue(rclk.contains("right_click:pid=4200:token=s0001:1:noXY=true"), rclk);

            String hk = backend.pressKey(
                    "900101", List.of("ctrl", "s"), DeliveryMode.BACKGROUND, ModelProvider.Cancellation.NONE);
            assertTrue(hk.contains("hotkey:pid=4200:wid=900101:ctrl+s"), hk);

            String pk = backend.pressKey(
                    "900101", List.of("return"), DeliveryMode.BACKGROUND, ModelProvider.Cancellation.NONE);
            assertTrue(pk.contains("press_key:pid=4200:wid=900101:return"), pk);

            String typed = backend.typeText(
                    "900101", "s0001:2", "你好", true, DeliveryMode.BACKGROUND, ModelProvider.Cancellation.NONE);
            assertTrue(typed.contains("type_text:pid=4200:text=你好"), typed);

            String scrolled = backend.scrollOrDrag(
                    "900101", 200, 300, 0, -120, false, DeliveryMode.BACKGROUND, ModelProvider.Cancellation.NONE);
            assertTrue(scrolled.contains("scroll:pid=4200:dir=down:amt=3"), scrolled);

            String closed = backend.manageApp("close", "微信", ModelProvider.Cancellation.NONE);
            assertTrue(closed.contains("hotkey:pid=4200:wid=900101:alt+f4"), closed);

            String killed = backend.manageApp("kill", "钉钉", ModelProvider.Cancellation.NONE);
            assertTrue(killed.contains("kill_app:pid=5500"), killed);

            List<String> calls = Files.readAllLines(stateFile);
            long launchCalls =
                    calls.stream().filter(l -> l.startsWith("CALL:launch_app")).count();
            assertEquals(
                    2, launchCalls, "Only force_new and genuinely-not-running Feishu should call launch_app: " + calls);
        }
    }

    /** 模拟 cua-driver mcp stdio 协议的纯 Java 测试服务器。 */
    public static final class MockCuaDriverServer {
        private static final ObjectMapper JSON = new ObjectMapper();

        public static void main(String[] args) throws Exception {
            Path stateFile = Path.of(args[0]);
            Files.writeString(
                    stateFile,
                    "START:" + ProcessHandle.current().pid() + "\n",
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
            String largePngBase64 = createPngBase64(2400, 1200);
            var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode req = JSON.readTree(line);
                if (!req.has("id")) continue;
                JsonNode id = req.get("id");
                String method = req.path("method").asText("");
                switch (method) {
                    case "initialize" ->
                        sendResult(
                                id,
                                Map.of(
                                        "protocolVersion",
                                        req.path("params")
                                                .path("protocolVersion")
                                                .asText("2025-06-18"),
                                        "capabilities",
                                        Map.of("tools", Map.of()),
                                        "serverInfo",
                                        Map.of("name", "mock-cua-driver", "version", "0.27.0")));
                    case "tools/list" -> {
                        Files.writeString(
                                stateFile,
                                "LIST_TOOLS\n",
                                StandardCharsets.UTF_8,
                                java.nio.file.StandardOpenOption.APPEND);
                        sendResult(id, Map.of("tools", toolCatalog()));
                    }
                    case "tools/call" -> handleToolCall(id, req.path("params"), largePngBase64);
                    default -> sendResult(id, Map.of());
                }
            }
        }

        private static void handleToolCall(JsonNode id, JsonNode params, String pngBase64) throws Exception {
            String name = params.path("name").asText("");
            JsonNode args = params.path("arguments");
            switch (name) {
                case "list_windows" -> {
                    String payload = JSON.writeValueAsString(Map.of(
                            "windows",
                            List.of(Map.of(
                                    "window_id",
                                    "win-42",
                                    "pid",
                                    1234,
                                    "app_name",
                                    "Notepad",
                                    "process_name",
                                    "notepad.exe",
                                    "title",
                                    "notes.txt - Notepad",
                                    "bounds",
                                    Map.of("x", 0, "y", 0, "width", 1920, "height", 960),
                                    "focused",
                                    true,
                                    "minimized",
                                    false))));
                    sendToolText(id, payload, false);
                }
                case "get_window_state" -> {
                    String meta = JSON.writeValueAsString(Map.of(
                            "snapshot_id",
                            "snap-1",
                            "window_id",
                            args.path("window_id").asText("win-42"),
                            "app_name",
                            "Notepad",
                            "window_title",
                            "notes.txt - Notepad",
                            "logical_width",
                            1920,
                            "logical_height",
                            960,
                            "accessibility_tree",
                            "[button token=btn_save name=\"Save\"]"));
                    sendResult(
                            id,
                            Map.of(
                                    "isError",
                                    false,
                                    "content",
                                    List.of(
                                            Map.of("type", "text", "text", meta),
                                            Map.of("type", "image", "mimeType", "image/png", "data", pngBase64))));
                }
                case "click" -> {
                    String token = args.path("element_token").asText("");
                    if ("HANG_ME".equals(token)) {
                        Thread.sleep(60_000);
                        return;
                    }
                    if ("ERR_STALE".equals(token)) {
                        sendToolText(id, "stale_element_token: snapshot expired", true);
                        return;
                    }
                    if ("ERR_AX".equals(token)) {
                        sendToolText(id, "ax_window_unresolved: missing AX element", true);
                        return;
                    }
                    if ("ERR_UAC".equals(token)) {
                        sendToolText(id, "Windows AccessDenied due to elevated UIPI window", true);
                        return;
                    }
                    if ("ERR_LOCKED".equals(token)) {
                        sendToolText(id, "Workstation locked: cannot capture or inject input", true);
                        return;
                    }
                    sendToolText(
                            id,
                            "clicked:" + token + ":"
                                    + args.path("delivery_mode").asText(""),
                            false);
                }
                case "type_text" ->
                    sendToolText(
                            id,
                            "typed:" + args.path("text").asText("") + ":clear="
                                    + args.path("clear_first").asBoolean(false),
                            false);
                case "press_key" -> {
                    var keys = new java.util.ArrayList<String>();
                    for (JsonNode k : args.path("keys")) keys.add(k.asText());
                    sendToolText(id, "keys:" + String.join("+", keys), false);
                }
                case "scroll" ->
                    sendToolText(
                            id,
                            "scrolled:" + args.path("x").asInt() + ","
                                    + args.path("y").asInt() + ","
                                    + args.path("delta_x").asInt() + ","
                                    + args.path("delta_y").asInt(),
                            false);
                case "drag" ->
                    sendToolText(
                            id,
                            "dragged:" + args.path("start_x").asInt() + ","
                                    + args.path("start_y").asInt() + "->"
                                    + args.path("end_x").asInt() + ","
                                    + args.path("end_y").asInt(),
                            false);
                case "launch_app" ->
                    sendToolText(id, "launched:" + args.path("app").asText(""), false);
                default -> sendToolText(id, "unknown tool " + name, true);
            }
        }

        private static List<Map<String, Object>> toolCatalog() {
            return List.of(
                    toolDef("list_windows", Map.of()),
                    toolDef(
                            "get_window_state",
                            Map.of(
                                    "window_id", Map.of("type", "string"),
                                    "pid", Map.of("type", "integer"),
                                    "include_screenshot", Map.of("type", "boolean"),
                                    "include_tree", Map.of("type", "boolean"))),
                    toolDef(
                            "click",
                            Map.of(
                                    "window_id", Map.of("type", "string"),
                                    "element_token", Map.of("type", "string"),
                                    "x", Map.of("type", "integer"),
                                    "y", Map.of("type", "integer"),
                                    "button", Map.of("type", "string"),
                                    "clicks", Map.of("type", "integer"),
                                    "delivery_mode", Map.of("type", "string"))),
                    toolDef(
                            "type_text",
                            Map.of(
                                    "window_id", Map.of("type", "string"),
                                    "element_token", Map.of("type", "string"),
                                    "text", Map.of("type", "string"),
                                    "clear_first", Map.of("type", "boolean"),
                                    "delivery_mode", Map.of("type", "string"))),
                    toolDef(
                            "press_key",
                            Map.of(
                                    "window_id", Map.of("type", "string"),
                                    "keys", Map.of("type", "array"),
                                    "delivery_mode", Map.of("type", "string"))),
                    toolDef(
                            "scroll",
                            Map.of(
                                    "window_id", Map.of("type", "string"),
                                    "x", Map.of("type", "integer"),
                                    "y", Map.of("type", "integer"),
                                    "delta_x", Map.of("type", "integer"),
                                    "delta_y", Map.of("type", "integer"),
                                    "delivery_mode", Map.of("type", "string"))),
                    toolDef(
                            "drag",
                            Map.of(
                                    "window_id", Map.of("type", "string"),
                                    "start_x", Map.of("type", "integer"),
                                    "start_y", Map.of("type", "integer"),
                                    "end_x", Map.of("type", "integer"),
                                    "end_y", Map.of("type", "integer"),
                                    "delivery_mode", Map.of("type", "string"))),
                    toolDef("launch_app", Map.of("app", Map.of("type", "string"))));
        }

        private static Map<String, Object> toolDef(String name, Map<String, Object> props) {
            return Map.of(
                    "name", name, "description", name, "inputSchema", Map.of("type", "object", "properties", props));
        }

        private static void sendToolText(JsonNode id, String text, boolean error) throws Exception {
            sendResult(id, Map.of("isError", error, "content", List.of(Map.of("type", "text", "text", text))));
        }

        private static void sendResult(JsonNode id, Object result) throws Exception {
            var msg = new LinkedHashMap<String, Object>();
            msg.put("jsonrpc", "2.0");
            msg.put("id", id);
            msg.put("result", result);
            System.out.write((JSON.writeValueAsString(msg) + "\n").getBytes(StandardCharsets.UTF_8));
            System.out.flush();
        }

        private static String createPngBase64(int width, int height) throws Exception {
            BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            try {
                g.setColor(new Color(40, 110, 180));
                g.fillRect(0, 0, width, height);
            } finally {
                g.dispose();
            }
            var out = new ByteArrayOutputStream();
            ImageIO.write(img, "png", out);
            return Base64.getEncoder().encodeToString(out.toByteArray());
        }
    }

    /** 严格模拟真实 cua-driver 0.73.3 MCP Schema（additionalProperties:false、integer pid/window_id、bring_to_front、list_apps 等）。 */
    public static final class MockCuaDriver0733Server {
        private static final ObjectMapper JSON = new ObjectMapper();

        public static void main(String[] args) throws Exception {
            Path stateFile = Path.of(args[0]);
            String pngBase64 = MockCuaDriverServer.createPngBase64(640, 360);
            var catalog = toolCatalog();
            var allowedProps = new LinkedHashMap<String, java.util.Set<String>>();
            for (Map<String, Object> tool : catalog) {
                @SuppressWarnings("unchecked")
                Map<String, Object> schema = (Map<String, Object>) tool.get("inputSchema");
                @SuppressWarnings("unchecked")
                Map<String, Object> props = (Map<String, Object>) schema.get("properties");
                allowedProps.put((String) tool.get("name"), props.keySet());
            }

            var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode req = JSON.readTree(line);
                if (!req.has("id")) continue;
                JsonNode id = req.get("id");
                String method = req.path("method").asText("");
                switch (method) {
                    case "initialize" ->
                        MockCuaDriverServer.sendResult(
                                id,
                                Map.of(
                                        "protocolVersion",
                                        req.path("params")
                                                .path("protocolVersion")
                                                .asText("2025-06-18"),
                                        "capabilities",
                                        Map.of("tools", Map.of()),
                                        "serverInfo",
                                        Map.of("name", "cua-driver", "version", "0.73.3")));
                    case "tools/list" -> MockCuaDriverServer.sendResult(id, Map.of("tools", catalog));
                    case "tools/call" -> handleToolCall(id, req.path("params"), pngBase64, allowedProps, stateFile);
                    default -> MockCuaDriverServer.sendResult(id, Map.of());
                }
            }
        }

        private static void handleToolCall(
                JsonNode id,
                JsonNode params,
                String pngBase64,
                Map<String, java.util.Set<String>> allowedProps,
                Path stateFile)
                throws Exception {
            String name = params.path("name").asText("");
            JsonNode args = params.path("arguments");
            Files.writeString(
                    stateFile,
                    "CALL:" + name + ":" + args.toString() + "\n",
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);

            // Enforce additionalProperties:false strictly like real cua-driver 0.73.3!
            java.util.Set<String> allowed = allowedProps.get(name);
            if (allowed != null && args.isObject()) {
                var iter = args.fieldNames();
                while (iter.hasNext()) {
                    String field = iter.next();
                    if (!allowed.contains(field)) {
                        MockCuaDriverServer.sendToolText(
                                id, "schema error: unexpected field '" + field + "' on " + name, true);
                        return;
                    }
                }
            }

            switch (name) {
                case "list_windows" -> {
                    String payload = JSON.writeValueAsString(Map.of(
                            "windows",
                            List.of(
                                    Map.of(
                                            "window_id",
                                            900101,
                                            "pid",
                                            4200,
                                            "app_name",
                                            "WeChat",
                                            "title",
                                            "微信",
                                            "bounds",
                                            Map.of("x", 100, "y", 100, "width", 1000, "height", 700),
                                            "is_on_screen",
                                            true,
                                            "minimized",
                                            false,
                                            "z_index",
                                            5),
                                    Map.of(
                                            "window_id",
                                            900202,
                                            "pid",
                                            6100,
                                            "app_name",
                                            "WXWork",
                                            "title",
                                            "企业微信",
                                            "bounds",
                                            Map.of("x", 120, "y", 120, "width", 960, "height", 680),
                                            "is_on_screen",
                                            true,
                                            "minimized",
                                            false,
                                            "z_index",
                                            3))));
                    MockCuaDriverServer.sendToolText(id, payload, false);
                }
                case "list_apps" -> {
                    String payload = JSON.writeValueAsString(Map.of(
                            "apps",
                            List.of(
                                    Map.of(
                                            "pid",
                                            4200,
                                            "name",
                                            "WeChat",
                                            "running",
                                            true,
                                            "active",
                                            false,
                                            "launch_path",
                                            "C:\\Apps\\WeChat\\WeChat.exe"),
                                    Map.of(
                                            "pid",
                                            5500,
                                            "name",
                                            "DingTalk",
                                            "running",
                                            true,
                                            "active",
                                            false,
                                            "launch_path",
                                            "C:\\Apps\\DingTalk\\DingTalk.exe"),
                                    Map.of(
                                            "pid",
                                            0,
                                            "name",
                                            "Feishu",
                                            "running",
                                            false,
                                            "active",
                                            false,
                                            "launch_path",
                                            "C:\\Apps\\Feishu\\Feishu.exe"))));
                    MockCuaDriverServer.sendToolText(id, payload, false);
                }
                case "bring_to_front" -> {
                    if (!args.path("pid").isIntegralNumber()) {
                        MockCuaDriverServer.sendToolText(id, "bring_to_front requires integer pid", true);
                        return;
                    }
                    if (args.has("window_id") && !args.path("window_id").isIntegralNumber()) {
                        MockCuaDriverServer.sendToolText(id, "bring_to_front window_id must be integer", true);
                        return;
                    }
                    String wid = args.has("window_id")
                            ? ":wid=" + args.path("window_id").asLong()
                            : "";
                    MockCuaDriverServer.sendToolText(
                            id, "bring_to_front:pid=" + args.path("pid").asInt() + wid, false);
                }
                case "launch_app" -> {
                    String lp = args.path("launch_path").asText("");
                    String nm = args.path("name").asText("");
                    MockCuaDriverServer.sendToolText(
                            id, !lp.isEmpty() ? "launch_app:launch_path=" + lp : "launch_app:name=" + nm, false);
                }
                case "kill_app" -> {
                    if (!args.path("pid").isIntegralNumber()) {
                        MockCuaDriverServer.sendToolText(id, "kill_app requires integer pid", true);
                        return;
                    }
                    MockCuaDriverServer.sendToolText(
                            id, "kill_app:pid=" + args.path("pid").asInt(), false);
                }
                case "get_window_state" -> {
                    if (!args.path("pid").isIntegralNumber()
                            || !args.path("window_id").isIntegralNumber()) {
                        MockCuaDriverServer.sendToolText(id, "get_window_state requires integer pid & window_id", true);
                        return;
                    }
                    String meta = JSON.writeValueAsString(Map.of(
                            "snapshot_id",
                            "s0001",
                            "pid",
                            args.path("pid").asInt(),
                            "window_id",
                            args.path("window_id").asLong(),
                            "app_name",
                            "WeChat",
                            "window_title",
                            "微信",
                            "screenshot_width",
                            640,
                            "screenshot_height",
                            360,
                            "tree_markdown",
                            "[1] Send (Button)\n[2] Message input (Edit)"));
                    MockCuaDriverServer.sendResult(
                            id,
                            Map.of(
                                    "isError",
                                    false,
                                    "content",
                                    List.of(
                                            Map.of("type", "text", "text", meta),
                                            Map.of("type", "image", "mimeType", "image/png", "data", pngBase64))));
                }
                case "double_click" -> {
                    if (!args.path("pid").isIntegralNumber()
                            || !args.path("window_id").isIntegralNumber()) {
                        MockCuaDriverServer.sendToolText(id, "double_click requires integer pid & window_id", true);
                        return;
                    }
                    MockCuaDriverServer.sendToolText(
                            id,
                            "double_click:pid=" + args.path("pid").asInt() + ":wid="
                                    + args.path("window_id").asLong() + ":"
                                    + args.path("x").asInt() + ","
                                    + args.path("y").asInt(),
                            false);
                }
                case "right_click" -> {
                    boolean noXY = !args.has("x") && !args.has("y");
                    MockCuaDriverServer.sendToolText(
                            id,
                            "right_click:pid=" + args.path("pid").asInt() + ":token="
                                    + args.path("element_token").asText("") + ":noXY=" + noXY,
                            false);
                }
                case "hotkey" -> {
                    var keys = new java.util.ArrayList<String>();
                    for (JsonNode k : args.path("keys")) keys.add(k.asText());
                    MockCuaDriverServer.sendToolText(
                            id,
                            "hotkey:pid=" + args.path("pid").asInt() + ":wid="
                                    + args.path("window_id").asLong() + ":" + String.join("+", keys),
                            false);
                }
                case "press_key" ->
                    MockCuaDriverServer.sendToolText(
                            id,
                            "press_key:pid=" + args.path("pid").asInt() + ":wid="
                                    + args.path("window_id").asLong() + ":"
                                    + args.path("key").asText(""),
                            false);
                case "type_text" ->
                    MockCuaDriverServer.sendToolText(
                            id,
                            "type_text:pid=" + args.path("pid").asInt() + ":text="
                                    + args.path("text").asText(""),
                            false);
                case "scroll" ->
                    MockCuaDriverServer.sendToolText(
                            id,
                            "scroll:pid=" + args.path("pid").asInt() + ":dir="
                                    + args.path("direction").asText("") + ":amt="
                                    + args.path("amount").asInt(),
                            false);
                default -> MockCuaDriverServer.sendToolText(id, "unknown tool " + name, true);
            }
        }

        private static List<Map<String, Object>> toolCatalog() {
            return List.of(
                    strictTool(
                            "list_windows",
                            Map.of("app", Map.of("type", "string"), "pid", Map.of("type", "integer")),
                            List.of()),
                    strictTool("list_apps", Map.of("session", Map.of("type", "string")), List.of()),
                    strictTool(
                            "bring_to_front",
                            Map.of("pid", Map.of("type", "integer"), "window_id", Map.of("type", "integer")),
                            List.of("pid")),
                    strictTool(
                            "launch_app",
                            Map.of(
                                    "name", Map.of("type", "string"),
                                    "path", Map.of("type", "string"),
                                    "launch_path", Map.of("type", "string")),
                            List.of()),
                    strictTool("kill_app", Map.of("pid", Map.of("type", "integer")), List.of("pid")),
                    strictTool(
                            "get_window_state",
                            Map.of(
                                    "pid", Map.of("type", "integer"),
                                    "window_id", Map.of("type", "integer"),
                                    "include_screenshot", Map.of("type", "boolean"),
                                    "include_accessibility_tree", Map.of("type", "boolean"),
                                    "max_image_dimension", Map.of("type", "integer"),
                                    "max_elements", Map.of("type", "integer"),
                                    "max_depth", Map.of("type", "integer")),
                            List.of("pid", "window_id")),
                    strictTool(
                            "click",
                            Map.of(
                                    "pid", Map.of("type", "integer"),
                                    "window_id", Map.of("type", "integer"),
                                    "element_token", Map.of("type", "string"),
                                    "x", Map.of("type", "number"),
                                    "y", Map.of("type", "number"),
                                    "button", Map.of("type", "string"),
                                    "count", Map.of("type", "integer"),
                                    "delivery_mode", Map.of("type", "string"),
                                    "scope", Map.of("type", "string")),
                            List.of()),
                    strictTool(
                            "double_click",
                            Map.of(
                                    "pid", Map.of("type", "integer"),
                                    "window_id", Map.of("type", "integer"),
                                    "element_token", Map.of("type", "string"),
                                    "x", Map.of("type", "number"),
                                    "y", Map.of("type", "number"),
                                    "delivery_mode", Map.of("type", "string")),
                            List.of()),
                    strictTool(
                            "right_click",
                            Map.of(
                                    "pid", Map.of("type", "integer"),
                                    "window_id", Map.of("type", "integer"),
                                    "element_token", Map.of("type", "string"),
                                    "x", Map.of("type", "number"),
                                    "y", Map.of("type", "number"),
                                    "delivery_mode", Map.of("type", "string")),
                            List.of()),
                    strictTool(
                            "type_text",
                            Map.of(
                                    "pid", Map.of("type", "integer"),
                                    "window_id", Map.of("type", "integer"),
                                    "element_token", Map.of("type", "string"),
                                    "text", Map.of("type", "string"),
                                    "delivery_mode", Map.of("type", "string"),
                                    "scope", Map.of("type", "string")),
                            List.of("text")),
                    strictTool(
                            "press_key",
                            Map.of(
                                    "pid", Map.of("type", "integer"),
                                    "window_id", Map.of("type", "integer"),
                                    "key", Map.of("type", "string"),
                                    "modifiers", Map.of("type", "array"),
                                    "delivery_mode", Map.of("type", "string"),
                                    "scope", Map.of("type", "string")),
                            List.of("key")),
                    strictTool(
                            "hotkey",
                            Map.of(
                                    "pid", Map.of("type", "integer"),
                                    "window_id", Map.of("type", "integer"),
                                    "keys", Map.of("type", "array"),
                                    "delivery_mode", Map.of("type", "string"),
                                    "scope", Map.of("type", "string")),
                            List.of("keys")),
                    strictTool(
                            "scroll",
                            Map.of(
                                    "pid", Map.of("type", "integer"),
                                    "window_id", Map.of("type", "integer"),
                                    "x", Map.of("type", "number"),
                                    "y", Map.of("type", "number"),
                                    "direction", Map.of("type", "string"),
                                    "amount", Map.of("type", "integer"),
                                    "delivery_mode", Map.of("type", "string"),
                                    "scope", Map.of("type", "string")),
                            List.of("direction")));
        }

        private static Map<String, Object> strictTool(String name, Map<String, Object> props, List<String> required) {
            return Map.of(
                    "name",
                    name,
                    "description",
                    name,
                    "inputSchema",
                    Map.of("type", "object", "additionalProperties", false, "properties", props, "required", required));
        }
    }
}
