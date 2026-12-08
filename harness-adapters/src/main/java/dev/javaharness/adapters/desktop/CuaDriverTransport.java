package dev.javaharness.adapters.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/**
 * 面向长驻 {@code cua-driver mcp} 的 stdio MCP 传输层：
 * 1. 支持大帧（32 MiB）以承载高分屏截图响应，不限制长驻进程总消息数；
 * 2. 保留本机桌面会话环境变量（DISPLAY / WAYLAND_DISPLAY / XDG_SESSION_TYPE / USERPROFILE 等）；
 * 3. 捕获工具原始 inputSchema 以便自适应参数映射，收集最近 stderr 便于诊断，并在关闭/急停时强制清理整个进程树。
 */
final class CuaDriverTransport implements McpClientTransport {
    private static final int MAX_FRAME = 32 * 1024 * 1024;
    private static final int MAX_STDERR_TAIL = 8192;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JacksonMcpJsonMapper mapper = new JacksonMcpJsonMapper(JSON);
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<ProcessHandle> descendants = ConcurrentHashMap.newKeySet();
    private final Map<String, JsonNode> rawSchemas = new ConcurrentHashMap<>();
    private final List<String> command;
    private final Path cwd;
    private final Map<String, String> extraEnv;
    private final StringBuilder stderrTail = new StringBuilder();

    private volatile boolean closed;
    private volatile Process process;
    private volatile Consumer<Throwable> errors = ignored -> {};
    private Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler;

    CuaDriverTransport(List<String> command, Path cwd, Map<String, String> extraEnv) {
        this.command = List.copyOf(command);
        this.cwd = cwd;
        this.extraEnv = extraEnv == null ? Map.of() : Map.copyOf(extraEnv);
    }

    @Override
    public List<String> protocolVersions() {
        return List.of("2025-06-18", "2025-03-26", "2024-11-05");
    }

    @Override
    public void setExceptionHandler(Consumer<Throwable> errors) {
        this.errors = errors;
    }

    @Override
    public Mono<Void> connect(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
        return Mono.fromRunnable(() -> {
            this.handler = handler;
            synchronized (this) {
                if (closed) throw new IllegalStateException("cua-driver transport closed");
                try {
                    var builder = new ProcessBuilder(command);
                    if (cwd != null) builder.directory(cwd.toFile());
                    if (!extraEnv.isEmpty()) builder.environment().putAll(extraEnv);
                    process = builder.start();
                } catch (IOException error) {
                    throw new IllegalStateException("无法启动 cua-driver 进程：" + error.getMessage(), error);
                }
            }
            workers.execute(() -> {
                try (InputStream input = new BufferedInputStream(process.getInputStream())) {
                    String line;
                    while (!closed && (line = readLine(input)) != null) {
                        if (!line.isBlank()) receive(line);
                    }
                    if (!closed) errors.accept(new IOException("cua-driver 进程已退出"));
                } catch (Exception error) {
                    if (!closed) errors.accept(error);
                }
            });
            workers.execute(() -> {
                try (InputStream err = process.getErrorStream()) {
                    byte[] buffer = new byte[4096];
                    int count;
                    while ((count = err.read(buffer)) != -1) {
                        appendStderr(new String(buffer, 0, count, StandardCharsets.UTF_8));
                    }
                } catch (IOException ignored) {
                    // Process closed.
                }
            });
            workers.execute(() -> {
                try {
                    while (!closed && process.isAlive()) {
                        process.descendants().forEach(descendants::add);
                        Thread.sleep(150);
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
        });
    }

    @Override
    public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
        return Mono.fromFuture(() -> CompletableFuture.runAsync(
                () -> {
                    if (closed) throw new IllegalStateException("cua-driver transport closed");
                    Process current = process;
                    if (current == null || !current.isAlive()) {
                        throw new CompletionException(new IOException("cua-driver 进程未运行"));
                    }
                    try {
                        String body = mapper.writeValueAsString(message);
                        if (body.length() > MAX_FRAME) throw new IOException("MCP 请求超出大小限制");
                        OutputStream out = current.getOutputStream();
                        synchronized (out) {
                            out.write((body + "\n").getBytes(StandardCharsets.UTF_8));
                            out.flush();
                        }
                    } catch (Exception error) {
                        throw new CompletionException(error);
                    }
                },
                workers));
    }

    private void receive(String payload) throws Exception {
        JsonNode node = JSON.readTree(payload);
        if (node.path("result").path("tools").isArray()) {
            for (JsonNode tool : node.path("result").path("tools")) {
                String name = tool.path("name").asText("");
                if (!name.isBlank() && tool.has("inputSchema")) {
                    rawSchemas.put(name, tool.path("inputSchema").deepCopy());
                }
            }
        }
        handler.apply(Mono.just(McpSchema.deserializeJsonRpcMessage(mapper, payload)))
                .block(Duration.ofSeconds(10));
    }

    private static String readLine(InputStream input) throws IOException {
        var bytes = new ByteArrayOutputStream(256);
        int b;
        while ((b = input.read()) != -1 && b != '\n') {
            if (bytes.size() >= MAX_FRAME) throw new IOException("cua-driver MCP 响应行超过 32 MiB 上限");
            bytes.write(b);
        }
        if (b == -1 && bytes.size() == 0) return null;
        String text = bytes.toString(StandardCharsets.UTF_8);
        return text.endsWith("\r") ? text.substring(0, text.length() - 1) : text;
    }

    private void appendStderr(String chunk) {
        synchronized (stderrTail) {
            stderrTail.append(chunk);
            if (stderrTail.length() > MAX_STDERR_TAIL) {
                stderrTail.delete(0, stderrTail.length() - MAX_STDERR_TAIL);
            }
        }
    }

    String recentStderr() {
        synchronized (stderrTail) {
            return stderrTail.toString().strip();
        }
    }

    JsonNode schemaFor(String toolName) {
        JsonNode schema = rawSchemas.get(toolName);
        return schema == null ? null : schema.deepCopy();
    }

    boolean isAlive() {
        Process current = process;
        return !closed && current != null && current.isAlive();
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> type) {
        return mapper.convertValue(data, type);
    }

    @Override
    public Mono<Void> closeGracefully() {
        return Mono.fromRunnable(this::close);
    }

    @Override
    public void close() {
        Process owned;
        synchronized (this) {
            if (closed) return;
            closed = true;
            owned = process;
        }
        boolean interrupted = Thread.interrupted();
        try {
            if (owned != null) {
                owned.descendants().forEach(descendants::add);
                Thread closer = Thread.startVirtualThread(() -> {
                    try {
                        owned.getOutputStream().close();
                    } catch (IOException ignored) {
                        // Already closed.
                    }
                });
                try {
                    closer.join(500);
                    owned.waitFor(500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException error) {
                    interrupted = true;
                }
                owned.descendants().forEach(descendants::add);
                for (ProcessHandle child : descendants) {
                    if (child.isAlive()) child.destroyForcibly();
                }
                if (owned.isAlive()) {
                    owned.destroyForcibly();
                    try {
                        owned.waitFor(2, TimeUnit.SECONDS);
                    } catch (InterruptedException error) {
                        interrupted = true;
                    }
                }
            }
        } finally {
            workers.shutdownNow();
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
