package dev.javaharness.adapters.im;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 飞书（Lark）长连接 pbbp2.Frame 纯 Java Protobuf 线格式编解码器，零外部 Protobuf 依赖。
 *
 * <pre>
 * message Header { string key = 1; string value = 2; }
 * message Frame {
 *   uint64 seqID = 1;
 *   uint64 logID = 2;
 *   int32 service = 3;
 *   int32 method = 4;            // 0 = Control (ping/pong), 1 = Data (event/card)
 *   repeated Header headers = 5;
 *   string payloadEncoding = 6;
 *   string payloadType = 7;
 *   bytes payload = 8;
 * }
 * </pre>
 */
public final class FeishuPbbp2Codec {
    public static final int METHOD_CONTROL = 0;
    public static final int METHOD_DATA = 1;

    public record Header(String key, String value) {}

    public record Frame(
            long seqId,
            long logId,
            int service,
            int method,
            List<Header> headers,
            String payloadEncoding,
            String payloadType,
            byte[] payload) {
        public Frame {
            headers = headers == null ? List.of() : List.copyOf(headers);
            payloadEncoding = payloadEncoding == null ? "" : payloadEncoding;
            payloadType = payloadType == null ? "" : payloadType;
            payload = payload == null ? new byte[0] : payload;
        }

        public String header(String key) {
            for (Header h : headers) {
                if (key.equals(h.key())) return h.value();
            }
            return "";
        }
    }

    private FeishuPbbp2Codec() {}

    public static byte[] encode(Frame frame) {
        var out = new ByteArrayOutputStream();
        if (frame.seqId() != 0) writeVarintField(out, 1, frame.seqId());
        if (frame.logId() != 0) writeVarintField(out, 2, frame.logId());
        if (frame.service() != 0) writeVarintField(out, 3, frame.service());
        if (frame.method() != 0) writeVarintField(out, 4, frame.method());
        for (Header header : frame.headers()) {
            byte[] hb = encodeHeader(header);
            writeBytesField(out, 5, hb);
        }
        if (!frame.payloadEncoding().isEmpty()) {
            writeBytesField(out, 6, frame.payloadEncoding().getBytes(StandardCharsets.UTF_8));
        }
        if (!frame.payloadType().isEmpty()) {
            writeBytesField(out, 7, frame.payloadType().getBytes(StandardCharsets.UTF_8));
        }
        if (frame.payload().length > 0) {
            writeBytesField(out, 8, frame.payload());
        }
        return out.toByteArray();
    }

    public static Frame decode(byte[] data) {
        long seqId = 0;
        long logId = 0;
        int service = 0;
        int method = 0;
        var headers = new ArrayList<Header>();
        String payloadEncoding = "";
        String payloadType = "";
        byte[] payload = new byte[0];

        var reader = new Reader(data);
        while (reader.hasRemaining()) {
            long tag = reader.readVarint();
            int field = (int) (tag >>> 3);
            int wireType = (int) (tag & 0x7);
            switch (field) {
                case 1 -> seqId = reader.readVarint();
                case 2 -> logId = reader.readVarint();
                case 3 -> service = (int) reader.readVarint();
                case 4 -> method = (int) reader.readVarint();
                case 5 -> headers.add(decodeHeader(reader.readLengthDelimited()));
                case 6 -> payloadEncoding = new String(reader.readLengthDelimited(), StandardCharsets.UTF_8);
                case 7 -> payloadType = new String(reader.readLengthDelimited(), StandardCharsets.UTF_8);
                case 8 -> payload = reader.readLengthDelimited();
                default -> reader.skip(wireType);
            }
        }
        return new Frame(seqId, logId, service, method, headers, payloadEncoding, payloadType, payload);
    }

    private static byte[] encodeHeader(Header header) {
        var out = new ByteArrayOutputStream();
        if (header.key() != null && !header.key().isEmpty()) {
            writeBytesField(out, 1, header.key().getBytes(StandardCharsets.UTF_8));
        }
        if (header.value() != null && !header.value().isEmpty()) {
            writeBytesField(out, 2, header.value().getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    private static Header decodeHeader(byte[] bytes) {
        String key = "";
        String value = "";
        var reader = new Reader(bytes);
        while (reader.hasRemaining()) {
            long tag = reader.readVarint();
            int field = (int) (tag >>> 3);
            int wireType = (int) (tag & 0x7);
            switch (field) {
                case 1 -> key = new String(reader.readLengthDelimited(), StandardCharsets.UTF_8);
                case 2 -> value = new String(reader.readLengthDelimited(), StandardCharsets.UTF_8);
                default -> reader.skip(wireType);
            }
        }
        return new Header(key, value);
    }

    private static void writeVarintField(ByteArrayOutputStream out, int field, long value) {
        writeVarint(out, ((long) field << 3));
        writeVarint(out, value);
    }

    private static void writeBytesField(ByteArrayOutputStream out, int field, byte[] value) {
        writeVarint(out, ((long) field << 3) | 2);
        writeVarint(out, value.length);
        out.write(value, 0, value.length);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0) {
            out.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        out.write((int) v);
    }

    private static final class Reader {
        private final byte[] buf;
        private int pos;

        Reader(byte[] buf) {
            this.buf = buf == null ? new byte[0] : buf;
        }

        boolean hasRemaining() {
            return pos < buf.length;
        }

        long readVarint() {
            long result = 0;
            int shift = 0;
            while (pos < buf.length && shift < 64) {
                int b = buf[pos++] & 0xFF;
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
                shift += 7;
            }
            throw new IllegalArgumentException("Truncated varint in pbbp2 frame");
        }

        byte[] readLengthDelimited() {
            int len = (int) readVarint();
            if (len < 0 || pos + len > buf.length) {
                throw new IllegalArgumentException("Invalid length in pbbp2 frame: " + len);
            }
            byte[] slice = new byte[len];
            System.arraycopy(buf, pos, slice, 0, len);
            pos += len;
            return slice;
        }

        void skip(int wireType) {
            switch (wireType) {
                case 0 -> readVarint();
                case 1 -> pos = Math.min(buf.length, pos + 8);
                case 2 -> readLengthDelimited();
                case 5 -> pos = Math.min(buf.length, pos + 4);
                default -> pos = buf.length;
            }
        }
    }
}
