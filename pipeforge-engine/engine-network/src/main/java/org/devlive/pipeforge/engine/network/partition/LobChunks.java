/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.network.partition;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.devlive.pipeforge.engine.network.buffer.Buffer;
import org.devlive.pipeforge.engine.network.row.RowBuffer;
import org.devlive.pipeforge.engine.network.row.Varint;
import org.jspecify.annotations.Nullable;

/**
 * The {@code LOB_CHUNK} buffers of protocol 1.1 (section 4.1): {@code varint lobSeq}, {@code u8
 * flags} (bit 0 last, bit 1 file), then the bytes of the value, or with the file bit the name of a
 * file of the run's exchange directory that holds all of it. A producer queues one file chunk per
 * value; a consumer in the same worker takes the file, one over the network gets the content in
 * chunks of a buffer each.
 */
public final class LobChunks {

    public static final int LAST = 1;
    public static final int FILE = 2;

    private LobChunks() {}

    /**
     * A chunk as it arrived.
     *
     * @param data the content of a data chunk, or {@code null} for a file chunk
     * @param file the file name of a file chunk, or {@code null}
     */
    public record Chunk(int seq, boolean last, @Nullable ByteBuffer data, @Nullable String file) {}

    /** Reads a chunk buffer's content. */
    public static Chunk parse(ByteBuffer content) {
        int seq = Varint.readInt(content);
        int flags = content.get() & 0xFF;
        if ((flags & ~(LAST | FILE)) != 0) {
            throw new IllegalArgumentException("unknown chunk flags " + Integer.toBinaryString(flags));
        }
        if ((flags & FILE) != 0) {
            byte[] name = new byte[Varint.readInt(content)];
            content.get(name);
            return new Chunk(seq, true, null, new String(name, StandardCharsets.UTF_8));
        }
        return new Chunk(seq, (flags & LAST) != 0, content.slice(), null);
    }

    /**
     * The chunk of a value in file {@code name} of {@code directory}; recycling it deletes the file
     * if it is still there, which it is not once a consumer took it.
     */
    static Buffer file(int seq, Path directory, String name) {
        RowBuffer out = new RowBuffer(32 + name.length());
        out.writeVarint(seq);
        out.writeByte(LAST | FILE);
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        out.writeVarint(bytes.length);
        out.writeBytes(bytes);
        byte[] memory = out.toByteArray();
        Buffer buffer = new Buffer(memory, m -> delete(directory.resolve(name)));
        buffer.setKind(Buffer.Kind.LOB_CHUNK);
        buffer.setSize(memory.length);
        return buffer;
    }

    /** A chunk of {@code length} bytes of {@code data}. */
    static Buffer data(int seq, boolean last, byte[] data, int length) {
        RowBuffer out = new RowBuffer(length + 8);
        out.writeVarint(seq);
        out.writeByte(last ? LAST : 0);
        out.writeBytes(data, 0, length);
        return Buffer.unpooled(Buffer.Kind.LOB_CHUNK, out.toByteArray());
    }

    /** The bytes a data chunk adds to its content. */
    static final int OVERHEAD = 6;

    static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            // the run's directory goes when its last task on the worker ended
        }
    }
}
