/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.testkit;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.type.DataType;
import org.devlive.pipeforge.api.type.TypeRoot;
import org.devlive.pipeforge.testkit.data.TestTable;

/** What the testkit needs to know about a sink: where it writes a table and how to read it back. */
public interface SinkUnderTest {

    SinkFactory factory();

    /** Prepares the target system for {@code table} and returns the options of the sink node that write it. */
    Map<String, Object> options(TestTable table) throws Exception;

    /**
     * The rows the sink wrote for {@code table} with {@code options}, in any order; empty when the
     * target cannot be read back (e.g. a sink that discards rows). Then only the job result and the
     * row counters are checked.
     */
    Optional<List<Row>> readBack(TestTable table, Map<String, Object> options) throws Exception;

    /** Removes what the test wrote; called after every test job. */
    default void cleanup(TestTable table, Map<String, Object> options) throws Exception {}

    /**
     * Prepares the target system for all {@code tables} and returns the options of one sink node that
     * writes each of them to its own target, which {@link #readBack(TestTable, Map)} and {@link
     * #cleanup(TestTable, Map)} then read and remove table by table; empty when the sink writes one
     * table only. A sink that implements {@code SupportsMultiTable} must answer, or the {@code
     * multi-table} group fails.
     */
    default Optional<Map<String, Object>> options(List<TestTable> tables) throws Exception {
        return Optional.empty();
    }

    /**
     * Prepares a target for {@code table} that refuses the rows with NULL in {@code column}, for
     * example a table whose column is {@code NOT NULL} (see {@code TestData.requiring}), and returns
     * the options that write it; empty when the target cannot be made to refuse rows. The {@code
     * dirty} group then checks how the sink finds, skips and counts them.
     */
    default Optional<Map<String, Object>> optionsRefusingNull(TestTable table, String column) throws Exception {
        return Optional.empty();
    }

    /**
     * Native configuration to try on top of the options of {@code table}, for the {@code
     * native-config} group; empty for a sink without native configuration. A sink whose option rule
     * has native namespaces must answer, or the group fails.
     */
    default Optional<NativeConfig> nativeConfig(TestTable table) throws Exception {
        return Optional.empty();
    }

    /**
     * The options that write {@code table} into a target table that does not exist yet, for the
     * {@code schema} group: the sink creates it under the default {@code save-mode}; empty for a sink
     * without save modes. A sink that implements {@code SupportsSaveMode} must answer, or the group
     * fails. {@link #cleanup(TestTable, Map)} removes the table again.
     */
    default Optional<Map<String, Object>> optionsCreating(TestTable table) throws Exception {
        return Optional.empty();
    }

    /**
     * The native type of each column of the target table that {@code options} write, by column name,
     * as the target system describes it; empty when it cannot be told. The {@code schema} group
     * compares a created table with the write rows of the plugin's type mapping table.
     */
    default Optional<Map<String, String>> nativeTypes(TestTable table, Map<String, Object> options) throws Exception {
        return Optional.empty();
    }

    /** The logical types the sink supports; the {@code types} group skips the others with a reason. */
    default Set<TypeRoot> supportedTypes() {
        return EnumSet.allOf(TypeRoot.class);
    }

    default boolean supports(DataType type) {
        return supportedTypes().contains(type.root());
    }

    /**
     * Whether the target system can hold {@code value} of {@code type}, which the type supports; by
     * default every value. A system whose range is narrower than the logical type's, such as a
     * database whose 32-bit float stops short of {@link Float#MAX_VALUE}, answers false for the
     * values outside it, and the cases leave out the rows with such values.
     */
    default boolean holds(DataType type, Object value) {
        return true;
    }

    /** Rows of the large case of the {@code batch} group. */
    default int largeRowCount() {
        return 100_000;
    }
}
