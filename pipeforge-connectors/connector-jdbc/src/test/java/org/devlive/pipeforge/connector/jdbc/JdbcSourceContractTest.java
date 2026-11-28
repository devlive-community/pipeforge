/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.devlive.pipeforge.api.factory.SourceFactory;
import org.devlive.pipeforge.api.type.TypeRoot;
import org.devlive.pipeforge.testkit.NativeConfig;
import org.devlive.pipeforge.testkit.SourceContract;
import org.devlive.pipeforge.testkit.SourceUnderTest;
import org.devlive.pipeforge.testkit.data.TestTable;

/** The testkit's source groups over H2 with the generic dialect. */
class JdbcSourceContractTest extends SourceContract {

    /** The types of the ANSI dialect; arrays, maps, rows and JSON need a dialect of their own. */
    static final Set<TypeRoot> TYPES =
            EnumSet.complementOf(EnumSet.of(TypeRoot.ARRAY, TypeRoot.MAP, TypeRoot.ROW, TypeRoot.JSON, TypeRoot.NULL));

    /** H2 refuses a compatibility mode it does not know: proof that native properties reach the driver. */
    static final NativeConfig NATIVE =
            new NativeConfig(Map.of("jdbc.properties.MODE", "NoSuchMode"), "NoSuchMode", Map.of());

    private final H2 h2 = new H2("source-contract");

    /** {@code options} without its table, reading exactly {@code tables} with {@code tables.include}. */
    static Map<String, Object> include(Map<String, Object> options, List<TestTable> tables) {
        Map<String, Object> all = new LinkedHashMap<>(options);
        all.remove("table");
        all.put(
                "tables.include",
                tables.stream()
                        .map(t -> Pattern.quote(t.table().id().toQualifiedName()))
                        .toList());
        return all;
    }

    @Override
    protected SourceUnderTest source() {
        return new SourceUnderTest() {
            @Override
            public SourceFactory factory() {
                return new TestFactories.Source();
            }

            @Override
            public Map<String, Object> options(TestTable table) throws Exception {
                h2.drop(table.table().id());
                h2.create(table.table(), table.rows());
                return h2.options(table.table().id());
            }

            @Override
            public void cleanup(TestTable table) throws Exception {
                h2.drop(table.table().id());
            }

            @Override
            public Optional<Map<String, Object>> options(List<TestTable> tables) throws Exception {
                for (TestTable table : tables) {
                    h2.drop(table.table().id());
                    h2.create(table.table(), table.rows());
                }
                return Optional.of(include(h2.options(tables.get(0).table().id()), tables));
            }

            @Override
            public Optional<NativeConfig> nativeConfig(TestTable table) {
                return Optional.of(NATIVE);
            }

            @Override
            public Set<TypeRoot> supportedTypes() {
                return TYPES;
            }

            @Override
            public int largeRowCount() {
                return 20_000;
            }

            @Override
            public Map<String, Map<String, Object>> splitStrategies() {
                return Map.of(
                        "one split", Map.of("split.mode", "none"),
                        "ranges of the primary key", Map.of("split.count", 16));
            }
        };
    }
}
