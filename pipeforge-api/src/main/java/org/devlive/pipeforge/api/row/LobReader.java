/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.row;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * Reads large values from streams the way the engine keeps them: a value up to {@code
 * inlineThreshold} bytes becomes a plain {@code String} or {@code byte[]}, a larger one is spilled
 * to a new file of {@code directory} and becomes a {@link LobRef}. A value larger than {@code
 * maxBytes} is a bad row ({@code PF-DATA-0007}); what was spilled of it is deleted.
 *
 * @param inlineThreshold the largest value kept in memory ({@code lob.inline-threshold})
 * @param maxBytes the largest value ({@code lob.max-bytes})
 * @param directory where values are spilled; called the first time one is
 */
@Evolving
public record LobReader(long inlineThreshold, long maxBytes, Supplier<Path> directory) {

    /** Keeps every value in memory, however large: for engines without a disk to spill to. */
    public static final LobReader IN_MEMORY = new LobReader(Long.MAX_VALUE, Long.MAX_VALUE, () -> {
        throw new UnsupportedOperationException("no directory to spill to");
    });

    private static final int CHUNK = 64 * 1024;

    public LobReader {
        if (inlineThreshold < 0 || maxBytes < inlineThreshold) {
            throw new IllegalArgumentException(
                    "lob.inline-threshold " + inlineThreshold + " must be between 0 and lob.max-bytes " + maxBytes);
        }
    }

    /** The bytes of {@code content}, read to its end; the caller closes it. */
    public Object read(InputStream content) throws IOException {
        return read(out -> content.transferTo(out), false);
    }

    /** The characters of {@code content}, read to its end and kept as UTF-8; the caller closes it. */
    public Object read(Reader content) throws IOException {
        return read(
                out -> {
                    Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8);
                    content.transferTo(writer);
                    writer.flush();
                },
                true);
    }

    private interface Copy {
        void to(OutputStream out) throws IOException;
    }

    private Object read(Copy copy, boolean text) throws IOException {
        Spill spill = new Spill();
        try {
            copy.to(spill);
            spill.close();
        } catch (IOException | RuntimeException e) {
            spill.discard();
            throw e;
        }
        if (spill.file == null) {
            byte[] bytes = spill.memory.toByteArray();
            return text ? new String(bytes, StandardCharsets.UTF_8) : bytes;
        }
        return LobRef.ofFile(spill.file, spill.count, text);
    }

    /** Holds bytes in memory up to the threshold, then in a file; refuses more than the limit. */
    private final class Spill extends OutputStream {
        final ByteArrayOutputStream memory = new ByteArrayOutputStream();

        @Nullable
        Path file;

        @Nullable
        OutputStream out;

        long count;

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            // in pieces, so that a large write spills what fits before it is refused
            for (int done = 0; done < len; ) {
                int piece = Math.min(len - done, 8192);
                writePiece(b, off + done, piece);
                done += piece;
            }
        }

        private void writePiece(byte[] b, int off, int len) throws IOException {
            if (count + len > maxBytes) {
                throw PipeForgeException.of(ErrorCode.ROW_TOO_LARGE)
                        .param("table", "a large value")
                        .param("bytes", count + len)
                        .param("setting", "lob.max-bytes")
                        .param("limit", maxBytes)
                        .build();
            }
            count += len;
            OutputStream target = out;
            if (target == null && count > inlineThreshold) {
                Path dir = Files.createDirectories(directory.get());
                Path created = Files.createTempFile(dir, "lob-", ".bin");
                file = created;
                target = new java.io.BufferedOutputStream(Files.newOutputStream(created), CHUNK);
                memory.writeTo(target);
                memory.reset();
                out = target;
            }
            if (target != null) {
                target.write(b, off, len);
            } else {
                memory.write(b, off, len);
            }
        }

        @Override
        public void close() throws IOException {
            if (out != null) {
                out.close();
            }
        }

        void discard() {
            try {
                close();
            } catch (IOException e) {
                // deleted below
            }
            if (file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    // the task's work directory goes when the task ends
                }
            }
        }
    }
}
