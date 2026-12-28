package dev.javaharness.spi.run;

import dev.javaharness.spi.model.ModelImage;
import java.util.List;
import java.util.Objects;

/**
 * 用户随提问附带的输入：context 是引用文件、上传文本等整理成的 {@code <attached_context>} 块，
 * 随本轮用户消息进入会话历史；images 只随本轮请求发送，历史中由 context 里的图片占位代替。
 */
public record RunInput(
        String context, List<ModelImage> images, String identity, List<String> attachmentIds, boolean interactive) {
    /** Background integrations cannot opt in through text, tool parameters or a client-side session id. */
    public RunInput(String context, List<ModelImage> images, String identity, List<String> attachmentIds) {
        this(context, images, identity, attachmentIds, false);
    }

    /** Only the local interactive controller and its follow-ups set this origin. */
    public RunInput fromComposer() {
        return new RunInput(context, images, identity, attachmentIds, true);
    }

    public static final String TAG = "<attached_context>";
    public static final RunInput EMPTY = new RunInput("", List.of());

    public RunInput(String context, List<ModelImage> images) {
        this(context, images, contentIdentity(context, images), List.of());
    }

    /** Embedded callers do not have stable attachment ids; hash their framed content instead. */
    private static String contentIdentity(String context, List<ModelImage> images) {
        if (context.isEmpty() && (images == null || images.isEmpty())) return "";
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            java.util.function.Consumer<String> add = value -> {
                byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                digest.update(
                        java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            };
            add.accept(context);
            if (images != null)
                for (var image : images) {
                    add.accept(image.name());
                    add.accept(image.mediaType());
                    add.accept(image.data());
                }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    public RunInput {
        Objects.requireNonNull(identity);
        attachmentIds = List.copyOf(attachmentIds);
        Objects.requireNonNull(context);
        images = images == null ? List.of() : List.copyOf(images);
        if (!context.isEmpty() && !context.startsWith(TAG))
            throw new IllegalArgumentException("Invalid attached context");
    }

    public boolean empty() {
        return context.isEmpty() && images.isEmpty();
    }
}
