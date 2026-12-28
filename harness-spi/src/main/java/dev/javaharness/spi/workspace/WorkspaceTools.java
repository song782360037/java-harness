package dev.javaharness.spi.workspace;

import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import java.util.List;

/** 运行可在工作区上执行的工具集合，实现通常以装饰器方式逐层叠加。 */
public interface WorkspaceTools {
    enum Evidence {
        NONE,
        PLAN_OPEN,
        PLAN_DONE,
        PLAN_NEEDS_TEST,
        PENDING,
        APPLIED,
        MIXED,
        TEST_OK,
        TEST_FAILED,
        COMMAND_OK,
        COMMAND_FAILED,
        COMMAND_BLOCKED
    }

    /** Host-only identity. Never copy a raw command or directory into model instructions. */
    record TestTarget(String directory, String command) {}

    record Result(boolean success, String output, List<ModelImage> images, Evidence evidence, TestTarget testTarget) {
        public Result(boolean success, String output, List<ModelImage> images, Evidence evidence) {
            this(success, output, images, evidence, null);
        }

        public Result(boolean success, String output, List<ModelImage> images) {
            this(success, output, images, Evidence.NONE);
        }

        public Result(boolean success, String output) {
            this(success, output, List.of());
        }

        public Result {
            output = output == null ? "" : output;
            images = images == null ? List.of() : List.copyOf(images);
        }

        /** Keep trusted execution metadata when decorating or redacting tool output. */
        public Result withOutput(String content) {
            return new Result(success, content, images, evidence, testTarget);
        }
    }

    String workspace();

    List<ToolDefinition> definitions();

    Result execute(ToolCall call, ModelProvider.Cancellation cancellation) throws Exception;

    default Result execute(String runId, ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
        return execute(call, cancellation);
    }

    static WorkspaceTools disabled() {
        return new WorkspaceTools() {
            public String workspace() {
                return "";
            }

            public List<ToolDefinition> definitions() {
                return List.of();
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancellation) {
                return new Result(false, "未配置工作区");
            }
        };
    }
}
