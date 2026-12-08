package dev.javaharness.spi.desktop;

import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelProvider;
import java.util.List;

/**
 * 纯 JDK 的本机跨平台桌面控制后端契约（Computer Use）。
 * 实现负责驱动底层无障碍/截图服务，并响应协作式取消与紧急停止。
 */
public interface ComputerUseBackend extends AutoCloseable {
    enum DeliveryMode {
        BACKGROUND,
        FOREGROUND
    }

    record Health(
            boolean available,
            String os,
            String sessionType,
            String driverVersion,
            boolean accessibilityGranted,
            boolean screenCaptureGranted,
            String message,
            List<String> hints) {
        public Health {
            os = os == null ? "" : os;
            sessionType = sessionType == null ? "" : sessionType;
            driverVersion = driverVersion == null ? "" : driverVersion;
            message = message == null ? "" : message;
            hints = hints == null ? List.of() : List.copyOf(hints);
        }
    }

    record WindowInfo(
            String windowId,
            String appName,
            String processName,
            String title,
            int x,
            int y,
            int width,
            int height,
            boolean focused,
            boolean minimized) {
        public WindowInfo {
            windowId = windowId == null ? "" : windowId;
            appName = appName == null ? "" : appName;
            processName = processName == null ? "" : processName;
            title = title == null ? "" : title;
        }
    }

    record Observation(
            String snapshotId,
            String targetWindowId,
            String appName,
            String windowTitle,
            int logicalWidth,
            int logicalHeight,
            int imageWidth,
            int imageHeight,
            String accessibilityTree,
            ModelImage screenshot) {
        public Observation {
            snapshotId = snapshotId == null ? "" : snapshotId;
            targetWindowId = targetWindowId == null ? "" : targetWindowId;
            appName = appName == null ? "" : appName;
            windowTitle = windowTitle == null ? "" : windowTitle;
            accessibilityTree = accessibilityTree == null ? "" : accessibilityTree;
        }
    }

    Health checkHealth(ModelProvider.Cancellation cancellation) throws Exception;

    List<WindowInfo> listWindows(ModelProvider.Cancellation cancellation) throws Exception;

    Observation observe(
            String windowId,
            boolean includeTree,
            boolean includeScreenshot,
            int maxImageEdge,
            ModelProvider.Cancellation cancellation)
            throws Exception;

    String click(
            String windowId,
            String elementToken,
            Integer logicalX,
            Integer logicalY,
            String button,
            int clicks,
            DeliveryMode mode,
            ModelProvider.Cancellation cancellation)
            throws Exception;

    String typeText(
            String windowId,
            String elementToken,
            String text,
            boolean clearFirst,
            DeliveryMode mode,
            ModelProvider.Cancellation cancellation)
            throws Exception;

    String pressKey(String windowId, List<String> keys, DeliveryMode mode, ModelProvider.Cancellation cancellation)
            throws Exception;

    String scrollOrDrag(
            String windowId,
            int startX,
            int startY,
            int deltaX,
            int deltaY,
            boolean drag,
            DeliveryMode mode,
            ModelProvider.Cancellation cancellation)
            throws Exception;

    String manageApp(String action, String appOrWindowId, ModelProvider.Cancellation cancellation) throws Exception;

    /** 紧急停止：立即中断当前正在执行的桌面驱动调用或回收挂起子进程。 */
    void interruptActive();

    @Override
    void close();
}
