/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The connection of a sink task, opened on first use with auto-commit off. The writers of all
 * tables of a task share it: each writes a batch in a transaction of its own and commits it before
 * the next, so one connection serves any number of tables. A broken connection is closed with
 * {@link #reset()}; the next use opens a new one, and {@link #generation()} tells writers to
 * prepare their statements again.
 */
final class JdbcSession implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcSession.class);

    private final JdbcSinkConfig config;
    private final JdbcDialect dialect;
    private final ClassLoader loader;
    private @Nullable Connection connection;
    private long generation;

    JdbcSession(JdbcSinkConfig config, JdbcDialect dialect, ClassLoader loader) {
        this.config = config;
        this.dialect = dialect;
        this.loader = loader;
    }

    Connection connection() throws SQLException {
        Connection open = connection;
        if (open == null) {
            open = JdbcConnections.open(config.connection(), dialect, loader, config.node());
            open.setAutoCommit(false);
            connection = open;
        }
        return open;
    }

    /** The connection if one is open. */
    @Nullable
    Connection current() {
        return connection;
    }

    /** Changes each time a new connection replaces a broken one. */
    long generation() {
        return generation;
    }

    /** Closes a broken connection; statements prepared on it are of no use any more. */
    void reset() {
        Connection open = connection;
        connection = null;
        generation++;
        if (open != null) {
            try {
                open.close();
            } catch (SQLException e) {
                LOG.debug("{}: closing a broken connection failed", config.node(), e);
            }
        }
    }

    @Override
    public void close() throws SQLException {
        Connection open = connection;
        connection = null;
        if (open != null) {
            open.close();
        }
    }
}
