/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The streams bound to a batch: large values go to the driver as streams, which it reads when the
 * batch runs; they are closed after it, whether it succeeded or not. One scope per thread at a
 * time; a stream bound outside a scope is left to its owner.
 */
public final class JdbcStreams implements AutoCloseable {

    private static final ThreadLocal<JdbcStreams> CURRENT = new ThreadLocal<>();

    private final List<Closeable> open = new ArrayList<>();

    private JdbcStreams() {}

    /** Starts the scope of a batch on this thread. */
    static JdbcStreams open() {
        JdbcStreams scope = new JdbcStreams();
        CURRENT.set(scope);
        return scope;
    }

    /** {@code stream}, closed when the scope of the batch closes. */
    public static <T extends Closeable> T track(T stream) {
        JdbcStreams scope = CURRENT.get();
        if (scope != null) {
            scope.open.add(stream);
        }
        return stream;
    }

    @Override
    public void close() {
        CURRENT.remove();
        for (Closeable stream : open) {
            try {
                stream.close();
            } catch (IOException e) {
                // nothing more to read from it
            }
        }
        open.clear();
    }
}
