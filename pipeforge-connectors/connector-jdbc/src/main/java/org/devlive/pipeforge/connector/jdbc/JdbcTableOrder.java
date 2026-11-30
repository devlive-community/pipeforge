/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

/** In which order a source of many tables hands out the splits of its tables ({@code table-order}). */
public enum JdbcTableOrder {
    /** The largest tables first, by the database's statistics, so that no large table is left for last. */
    SIZE_DESC,
    /** By qualified name. */
    NAME
}
