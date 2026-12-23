// Java port of Meta Muse Gadget SDK protobuf envelope/framing, Apache-2.0.
package com.takemako.rokidmuse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Protobuf framing & 65489-byte Noise chunking for Meta Muse WebSocket transport. */
final class MuseWire {
    private static final int MAX_CHUNK_SIZE = 65489;
    private static final SecureRandom RNG = new SecureRandom();

    static final class Field {
        final int f;
        final long n;
        final boolean hasNumber;
        final byte[] data;

        Field(int f, long n) {
            this.f = f;
            this.n = n;
            this.hasNumber = true;
            this.data = null;
        }

        Field(int f, byte[] data) {
            this.f = f;
            this.n = 0;
            this.hasNumber = false;
            this.data = data;
        }
    }

    static final class Frame {
        int id;
        int kind;
        int status;
        byte[] data = Noise.EMPTY;
        boolean end;
    }

    static byte[] varint(long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(10);
        long v = value;
        while ((v & ~0x7FL) != 0) {
            out.write((int) ((v & 0x7FL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) v);
        return out.toByteArray();
    }

    static byte[] v(int fieldNum, long value) {
        return Noise.concat(varint((long) fieldNum * 8L), varint(value));
    }

    static byte[] b(int fieldNum, byte[] data) {
        return Noise.concat(varint((long) fieldNum * 8L + 2L), varint(data.length), data);
    }

    static byte[] s(int fieldNum, String str) {
        return b(fieldNum, str.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] envelope(int streamId, int kind, byte[] body) {
        return b(2, Noise.concat(v(1, streamId), b(kind, body)));
    }

    static byte[] request(
            int streamId,
            String path,
            byte[] body,
            boolean end,
            List<String[]> headers,
            String method) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            out.write(s(1, method));
            out.write(s(2, path));
            if (headers != null) {
                for (String[] h : headers) {
                    out.write(b(3, Noise.concat(s(1, h[0]), s(2, h[1]))));
                }
            }
            if (body != null && body.length > 0) {
                out.write(b(4, body));
            }
            if (end) {
                out.write(v(5, 1));
            }
        } catch (IOException ignored) {
        }
        return envelope(streamId, 2, out.toByteArray());
    }

    static byte[] bodyChunk(int streamId, byte[] data, boolean end) {
        byte[] part1 = (data != null && data.length > 0) ? b(1, data) : Noise.EMPTY;
        byte[] part2 = end ? v(2, 1) : Noise.EMPTY;
        return envelope(streamId, 4, Noise.concat(part1, part2));
    }

    static List<byte[]> chunks(byte[] data) throws IOException {
        long id = RNG.nextLong();
        int total = Math.max(1, (data.length + MAX_CHUNK_SIZE - 1) / MAX_CHUNK_SIZE);
        if (total > 256) throw new IOException("Noise message is too large");
        List<byte[]> out = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            int start = i * MAX_CHUNK_SIZE;
            int end = Math.min(data.length, start + MAX_CHUNK_SIZE);
            byte[] slice = Arrays.copyOfRange(data, start, end);
            out.add(Noise.concat(v(1, id), i > 0 ? v(2, i) : Noise.EMPTY, v(3, total), b(4, slice)));
        }
        return out;
    }

    static List<Field> parse(byte[] data) throws IOException {
        List<Field> fields = new ArrayList<>();
        int[] pos = new int[] {0};
        while (pos[0] < data.length) {
            long key = readVarint(data, pos);
            int f = (int) (key >>> 3);
            int type = (int) (key & 7L);
            if (f == 0) throw new IOException("Invalid protobuf field");
            if (type == 0) {
                fields.add(new Field(f, readVarint(data, pos)));
            } else if (type == 2) {
                long size = readVarint(data, pos);
                if (size < 0 || size > data.length - pos[0]) {
                    throw new IOException("Invalid protobuf length");
                }
                int end = pos[0] + (int) size;
                fields.add(new Field(f, Arrays.copyOfRange(data, pos[0], end)));
                pos[0] = end;
            } else if (type == 1 || type == 5) {
                pos[0] += (type == 1) ? 8 : 4;
                if (pos[0] > data.length) throw new IOException("Incomplete protobuf message");
            } else {
                throw new IOException("Invalid protobuf wire type");
            }
        }
        return fields;
    }

    private static long readVarint(byte[] data, int[] pos) throws IOException {
        long out = 0;
        for (int i = 0; i < 10; i++) {
            if (pos[0] >= data.length) throw new IOException("Incomplete protobuf message");
            int n = data[pos[0]++] & 0xFF;
            if (i == 9 && (n & 0xFE) != 0) throw new IOException("Protobuf varint overflow");
            out |= ((long) (n & 0x7F)) << (i * 7);
            if ((n & 0x80) == 0) return out;
        }
        throw new IOException("Protobuf varint overflow");
    }

    private static long num(List<Field> fields, int fieldNum, long defVal) {
        long res = defVal;
        for (Field field : fields) {
            if (field.f == fieldNum && field.hasNumber) res = field.n;
        }
        return res;
    }

    private static byte[] bytes(List<Field> fields, int fieldNum) {
        byte[] res = Noise.EMPTY;
        for (Field field : fields) {
            if (field.f == fieldNum && field.data != null) res = field.data;
        }
        return res;
    }

    static final class Decoder {
        private static final class Assembly {
            final byte[][] chunks;
            int count;
            int size;
            final long created;

            Assembly(int total, long now) {
                this.chunks = new byte[total][];
                this.created = now;
            }
        }

        private final Map<Long, Assembly> pending = new HashMap<>();
        private boolean dead;

        synchronized Frame decode(byte[] raw) throws IOException {
            if (dead) throw new IOException("Noise decoder is closed");
            try {
                return decodeInner(raw);
            } catch (IOException e) {
                dead = true;
                throw e;
            }
        }

        private Frame decodeInner(byte[] raw) throws IOException {
            List<Field> fields = parse(raw);
            long id = num(fields, 1, 0L);
            int total = (int) num(fields, 3, 1L);
            int index = (int) num(fields, 2, 0L);
            byte[] chunk = bytes(fields, 4);
            if (total < 1 || total > 256 || index < 0 || index >= total || chunk.length > MAX_CHUNK_SIZE) {
                throw new IOException("Invalid Noise chunk");
            }
            long now = System.currentTimeMillis();
            Iterator<Map.Entry<Long, Assembly>> it = pending.entrySet().iterator();
            while (it.hasNext()) {
                if (now - it.next().getValue().created > 60_000L) it.remove();
            }
            Assembly a = pending.get(id);
            if (a == null) {
                if (pending.size() >= 16) throw new IOException("Too many Noise chunks");
                a = new Assembly(total, now);
                pending.put(id, a);
            }
            if (a.chunks.length != total || a.chunks[index] != null) {
                throw new IOException("Duplicate or conflicting Noise chunk");
            }
            a.chunks[index] = chunk;
            a.count++;
            a.size += chunk.length;
            if (a.size > 16 * 1024 * 1024) throw new IOException("Noise chunk payload too large");
            if (a.count < total) return null;

            pending.remove(id);
            byte[] assembled = Noise.concat(a.chunks);
            List<Field> envFields = parse(assembled);
            byte[] svcBytes = bytes(envFields, 1);
            List<Field> svcFields = parse(svcBytes);

            Frame frame = new Frame();
            frame.id = (int) num(svcFields, 1, 0L);
            for (Field f : svcFields) {
                if (f.f >= 2 && f.f <= 5 && f.data != null) {
                    frame.kind = f.f;
                    List<Field> app = parse(f.data);
                    if (f.f == 3) {
                        frame.status = (int) num(app, 1, 0L);
                        frame.data = bytes(app, 3);
                        frame.end = num(app, 4, 0L) != 0L;
                    } else if (f.f == 4) {
                        frame.data = bytes(app, 1);
                        frame.end = num(app, 2, 0L) != 0L;
                    } else if (f.f == 5) {
                        frame.data = bytes(app, 2);
                        frame.end = true;
                    } else {
                        throw new IOException("Unsupported cloud request frame");
                    }
                }
            }
            if (frame.kind == 0) throw new IOException("Empty ServiceFrame");
            return frame;
        }
    }
}
