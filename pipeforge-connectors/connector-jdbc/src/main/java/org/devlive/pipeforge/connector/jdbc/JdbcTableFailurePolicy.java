/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

/** What a source of many tables does when one of them cannot be read ({@code table.failure-policy}). */
public enum JdbcTableFailurePolicy {
    /** The job fails. */
    FAIL,
    /**
     * The table is left out and the others are read: one that cannot be described while planning,
     * split, or queried. Losing the connection, transient errors and bad rows are not about the table
     * and still fail as before, as do mistakes in the options.
     */
    SKIP
}
