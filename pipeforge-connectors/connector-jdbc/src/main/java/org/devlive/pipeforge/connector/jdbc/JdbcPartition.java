/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

/**
 * A native partition of a table.
 *
 * @param name the partition as the dialect names it in {@link JdbcDialect#from}
 * @param rows its rows by the database's statistics; -1 when they say nothing
 */
public record JdbcPartition(String name, long rows) {}
