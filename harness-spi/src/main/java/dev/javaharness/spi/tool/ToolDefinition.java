package dev.javaharness.spi.tool;

import java.util.Map;

/** 提供给模型的工具：名称、描述与 JSON Schema 参数定义。 */
public record ToolDefinition(String name, String description, Map<String, Object> parameters, Policy policy) {
    public enum Policy {
        SERIAL,
        PARALLEL_READ,
        DISCOVERABLE
    }

    public ToolDefinition(String name, String description, Map<String, Object> parameters) {
        this(name, description, parameters, Policy.SERIAL);
    }

    public ToolDefinition {
        parameters = Map.copyOf(parameters);
        if (policy == null) policy = Policy.SERIAL;
    }

    /** Reserve one discovery slot rather than charging every deferred schema against the provider limit. */
    public static int visibleCount(java.util.List<ToolDefinition> tools) {
        int deferred = (int) tools.stream()
                .filter(tool -> tool.policy == Policy.DISCOVERABLE)
                .count();
        return deferred > 8 || tools.size() > 120 && deferred > 2 ? tools.size() - deferred + 2 : tools.size();
    }
}
