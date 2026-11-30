/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.capability;

import java.util.List;
import java.util.Objects;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.sink.SinkContext;
import org.devlive.pipeforge.api.table.CatalogTable;

/**
 * Sink capability: prepares the target tables before a run writes (parallel batch design, section
 * 7). While planning the sink says what it would do, without changing anything: the statements
 * the plan shows and {@code run --dry-run} prints. When a run starts for the first time the engine
 * has it apply them; a run that starts from a checkpoint or savepoint applies nothing, so that
 * {@link SchemaSaveMode#RECREATE} and {@link DataSaveMode#TRUNCATE} never clear rows it wrote.
 *
 * <p>A sink with this capability declares {@link SaveModeOptions#ALL} in its option rule.
 */
@Evolving
public interface SupportsSaveMode {

    /** What to do with the target table ({@code save-mode}). */
    enum SchemaSaveMode {
        /** Create the table from the input schema when it does not exist; the default. */
        CREATE_IF_NOT_EXISTS,
        /** Drop the table and create it anew. */
        RECREATE,
        /** Fail when the table exists. */
        ERROR_IF_EXISTS,
        /** Leave the table alone; it must exist. */
        IGNORE
    }

    /** What to do with the rows already in the target table ({@code data-save-mode}). */
    enum DataSaveMode {
        /** Keep them and add the new rows; the default. */
        APPEND,
        /** Remove them before writing. */
        TRUNCATE,
        /** Fail when the table has rows. */
        ERROR_IF_NOT_EMPTY
    }

    /** What a statement of a plan does. */
    enum Action {
        CREATE,
        DROP,
        TRUNCATE
    }

    /**
     * A statement a plan runs.
     *
     * @param text the statement as the target system runs it, e.g. {@code CREATE TABLE ...}
     */
    record Statement(Action action, String text) {
        public Statement {
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(text, "text");
        }
    }

    /**
     * How a column of the input is written (unified schema design, section 11).
     *
     * @param column the column of the input
     * @param target the column of the target table it is written into
     * @param nativeType the target's type of that column, as DDL writes it
     * @param rule what chose the type: {@code mapping table}, a type hint such as {@code
     *     type-hints.columns: shop.orders.note}, {@code type.lossy: allow}, or {@code existing table}
     *     for a column of a table that exists
     */
    record ColumnMapping(String column, String target, String nativeType, String rule) {
        public ColumnMapping {
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(nativeType, "nativeType");
            Objects.requireNonNull(rule, "rule");
        }
    }

    /**
     * What saving into one target table needs.
     *
     * @param table the target table
     * @param exists whether it exists while planning
     * @param statements what to run before the first write, in order; empty when nothing is needed
     * @param warnings problems that do not stop the run, such as a type hint that cannot hold the
     *     values of its column
     * @param columns how each column of the input is written, in the order of the input; empty when
     *     the sink does not say
     */
    record Plan(
            TableId table,
            boolean exists,
            List<Statement> statements,
            List<String> warnings,
            List<ColumnMapping> columns) {
        public Plan {
            Objects.requireNonNull(table, "table");
            statements = List.copyOf(statements);
            warnings = List.copyOf(warnings);
            columns = List.copyOf(columns);
        }

        /** A plan that does not say how the columns are written. */
        public Plan(TableId table, boolean exists, List<Statement> statements, List<String> warnings) {
            this(table, exists, statements, warnings, List.of());
        }
    }

    /**
     * Says what saving the input tables needs, while planning; changes nothing.
     *
     * @param inputs the tables the sink receives
     * @return one plan per target table
     * @throws Exception {@code PF-META-0003} for an existing table under {@link
     *     SchemaSaveMode#ERROR_IF_EXISTS}, {@code PF-META-0004} for a table with rows under {@link
     *     DataSaveMode#ERROR_IF_NOT_EMPTY}, {@code PF-META-0001} for a missing table under {@link
     *     SchemaSaveMode#IGNORE}
     */
    List<Plan> planSaveMode(
            SchemaSaveMode schemaSaveMode, DataSaveMode dataSaveMode, List<CatalogTable> inputs, SinkContext context)
            throws Exception;

    /**
     * Runs the statements of the plans, when a run starts for the first time and before any task
     * writes. The sink may check again what changed since planning, for example create a table only
     * if it still does not exist.
     */
    void applySaveMode(List<Plan> plans, SinkContext context) throws Exception;
}
