/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master.checkpoint;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;

/**
 * The schema registry in the metastore the server migrates (expand migration 6). Plain JDBC, the
 * same statements on H2, MySQL and PostgreSQL. Failures are {@code PF-CLUS-0013}.
 */
public final class JdbcSchemaRegistry implements SchemaRegistry {

    /** Two runs of a job may register a new version of a table at once; the later one tries again. */
    private static final int ATTEMPTS = 3;

    private final DataSource dataSource;
    private final String url;

    /**
     * @param url the metastore's URL without credentials, for messages
     */
    public JdbcSchemaRegistry(DataSource dataSource, String url) {
        this.dataSource = dataSource;
        this.url = url;
    }

    /**
     * Checks that the metastore has the registry, which a server of this version creates.
     *
     * @throws PipeForgeException {@code PF-CLUS-0013} otherwise
     */
    public void check() {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement =
                        connection.prepareStatement("SELECT COUNT(*) FROM schema_registry WHERE version < 0");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
        } catch (SQLException e) {
            throw unavailable(
                    "it has no schema_registry table; start a server of this version on it first, which migrates"
                            + " it (" + e.getMessage() + ")",
                    e);
        }
    }

    @Override
    public List<Version> register(String jobName, String runId, List<Entry> tables, Instant at) {
        SQLException last = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            try (Connection connection = dataSource.getConnection()) {
                return register(connection, jobName, runId, tables, at);
            } catch (SQLException e) {
                last = e;
            }
        }
        throw unavailable("registering the schemas of run " + runId + ": " + last.getMessage(), last);
    }

    private static List<Version> register(Connection c, String jobName, String runId, List<Entry> tables, Instant at)
            throws SQLException {
        boolean auto = c.getAutoCommit();
        c.setAutoCommit(false);
        try (PreparedStatement latest = c.prepareStatement(
                        "SELECT version, fingerprint FROM schema_registry WHERE table_key = ? ORDER BY version DESC");
                PreparedStatement insert = c.prepareStatement(
                        "INSERT INTO schema_registry (table_key, version, job_name, node_id, side, table_name,"
                                + " fingerprint, schema_json, applied_at, run_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
                PreparedStatement forget =
                        c.prepareStatement("DELETE FROM job_run_schema WHERE run_id = ? AND table_key = ?");
                PreparedStatement use = c.prepareStatement(
                        "INSERT INTO job_run_schema (run_id, table_key, version, registered_at) VALUES (?, ?, ?, ?)")) {
            latest.setMaxRows(1);
            // UTC without a zone, as the server reads the times of the metastore
            java.time.LocalDateTime now = java.time.LocalDateTime.ofInstant(at, java.time.ZoneOffset.UTC);
            List<Version> versions = new ArrayList<>();
            for (Entry entry : tables) {
                String key = TableSchemas.key(jobName, entry.nodeId(), entry.side(), entry.name());
                String fingerprint = entry.fingerprint();
                int version = 0;
                boolean same = false;
                latest.setString(1, key);
                try (ResultSet rows = latest.executeQuery()) {
                    if (rows.next()) {
                        version = rows.getInt(1);
                        same = fingerprint.equals(rows.getString(2));
                    }
                }
                if (!same) {
                    version++;
                    insert.setString(1, key);
                    insert.setInt(2, version);
                    insert.setString(3, jobName);
                    insert.setString(4, entry.nodeId());
                    insert.setString(5, entry.side().wire());
                    insert.setString(6, entry.name());
                    insert.setString(7, fingerprint);
                    insert.setString(8, TableSchemas.json(entry.table()));
                    insert.setObject(9, now);
                    insert.setString(10, runId);
                    insert.executeUpdate();
                }
                forget.setString(1, runId);
                forget.setString(2, key);
                forget.executeUpdate();
                use.setString(1, runId);
                use.setString(2, key);
                use.setInt(3, version);
                use.setObject(4, now);
                use.executeUpdate();
                versions.add(new Version(entry.nodeId(), entry.side(), entry.name(), version, fingerprint));
            }
            c.commit();
            return versions;
        } catch (SQLException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(auto);
        }
    }

    private PipeForgeException unavailable(String reason, Throwable cause) {
        return PipeForgeException.of(ErrorCode.METASTORE_UNAVAILABLE)
                .param("url", url)
                .param("reason", reason)
                .cause(cause)
                .build();
    }
}
