/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.row;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.devlive.pipeforge.api.annotation.Evolving;

/**
 * A large value of a {@code BYTES}, {@code STRING} or {@code JSON} column, held outside the row: a
 * reference that can be read any number of times, each time as a new stream. The logical type of
 * the column stays as it is; only how the value is carried differs. A reader gets one from {@link
 * org.devlive.pipeforge.api.source.ReaderContext#largeObject} when a value is larger than {@code
 * lob.inline-threshold}; smaller values stay plain {@code String}s and {@code byte[]}s.
 *
 * <p>A plugin that declares {@code lob: streaming} in its {@code plugin.yaml} may find a {@code
 * LobRef} where it expects a {@code String} or a {@code byte[]}, and reads it with {@link #open} or
 * {@link #openReader}; the engine turns references into plain values before rows reach the other
 * plugins. A reference is not a key: it cannot be compared, hashed or used to split.
 *
 * <p>Text is UTF-8: {@link #length()} counts its bytes.
 */
@Evolving
public interface LobRef {

    /** The bytes of the value; for text, of its UTF-8 encoding. */
    long length();

    /** Whether the value is text ({@code STRING} or {@code JSON}) rather than bytes. */
    boolean text();

    /** A new stream of the bytes of the value, from its start. */
    InputStream open() throws IOException;

    /** A new reader of the characters of a text value, from its start. */
    default Reader openReader() throws IOException {
        return new InputStreamReader(open(), StandardCharsets.UTF_8);
    }

    /**
     * The file that holds the value, when it is in one: the engine moves it between tasks of a
     * worker instead of copying it. {@code null} for a value in memory.
     */
    default @org.jspecify.annotations.Nullable Path file() {
        return null;
    }

    /**
     * Lets go of the content: a value spilled to a file deletes it. Reading afterwards fails. The
     * engine releases what is left when the task ends.
     */
    default void release() {}

    /** The whole value in memory: a {@code String} for text, a {@code byte[]} for bytes. */
    default Object materialize() {
        if (length() > Integer.MAX_VALUE - 8) {
            throw new IllegalStateException("a value of " + length() + " bytes does not fit in memory");
        }
        try (InputStream in = open()) {
            byte[] bytes = in.readAllBytes();
            return text() ? new String(bytes, StandardCharsets.UTF_8) : bytes;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read a large value", e);
        }
    }

    /** A value held in memory. */
    static LobRef of(byte[] content, boolean text) {
        return new InMemoryLob(content, text);
    }

    /**
     * A value held in {@code file}, which it owns: {@link #release()} deletes it.
     *
     * @param length the bytes of the file
     */
    static LobRef ofFile(Path file, long length, boolean text) {
        return new FileLob(file, length, text);
    }

    /** {@code value} itself, or the whole content of a reference ({@link #materialize()}). */
    static @org.jspecify.annotations.Nullable Object plain(@org.jspecify.annotations.Nullable Object value) {
        return value instanceof LobRef lob ? lob.materialize() : value;
    }
}
