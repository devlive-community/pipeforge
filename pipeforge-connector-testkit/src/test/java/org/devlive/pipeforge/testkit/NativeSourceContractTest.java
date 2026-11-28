/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.testkit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.factory.SourceFactory;
import org.devlive.pipeforge.testkit.data.TestTable;
import org.devlive.pipeforge.testkit.group.NativeConfigGroup;

/** A source with native options passes the {@code native-config} group. */
class NativeSourceContractTest extends SourceContract {

    /** The native fixture with a sensitive password. */
    static class NativeSource extends RowsSourceContractTest.RowsSource {
        private final SourceFactory factory;

        NativeSource(SourceFactory factory) {
            this.factory = factory;
        }

        @Override
        public SourceFactory factory() {
            return factory;
        }

        @Override
        public Map<String, Object> options(TestTable table) {
            Map<String, Object> options = new LinkedHashMap<>(super.options(table));
            options.put("password", "s3cret-value");
            return options;
        }

        @Override
        public Optional<NativeConfig> nativeConfig(TestTable table) {
            return Optional.of(FixtureConnectors.nativeConfig());
        }
    }

    @Override
    protected List<ContractGroup> groups(SourceUnderTest source) {
        return List.of(NativeConfigGroup.source(source));
    }

    @Override
    protected SourceUnderTest source() {
        return new NativeSource(new FixtureConnectors.NativeSourceFactory());
    }
}
