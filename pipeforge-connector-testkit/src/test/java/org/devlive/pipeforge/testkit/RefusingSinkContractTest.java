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
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.testkit.data.TestTable;
import org.devlive.pipeforge.testkit.group.DirtyGroup;

/** A sink whose target refuses NULLs passes the {@code dirty} group. */
class RefusingSinkContractTest extends SinkContract {

    /** The refusing fixture; with {@code report: false} it writes refused rows silently. */
    static class RefusingSink extends CollectSinkContractTest.CollectSink {
        private final boolean report;

        RefusingSink(boolean report) {
            this.report = report;
        }

        @Override
        public SinkFactory factory() {
            return new FixtureConnectors.RefusingSinkFactory();
        }

        @Override
        public Optional<Map<String, Object>> optionsRefusingNull(TestTable table, String column) {
            Map<String, Object> options = new LinkedHashMap<>(options(table));
            options.put("refuse-null", column);
            options.put("report", report);
            return Optional.of(options);
        }
    }

    @Override
    protected List<ContractGroup> groups(SinkUnderTest sink) {
        return List.of(DirtyGroup.sink(sink));
    }

    @Override
    protected SinkUnderTest sink() {
        return new RefusingSink(true);
    }
}
