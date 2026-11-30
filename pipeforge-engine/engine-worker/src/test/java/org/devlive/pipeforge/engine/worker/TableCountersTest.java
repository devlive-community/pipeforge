/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.worker;

import static org.assertj.core.api.Assertions.assertThat;

import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.engine.rpc.TableSnapshot;
import org.junit.jupiter.api.Test;

/** The counters of the tables of a node: periodic reports hold what changed, the last one everything. */
class TableCountersTest {

    static final TableId A = TableId.of("db", "a");
    static final TableId B = TableId.of("db", "b");

    @Test
    void reportsOnlyTheTablesThatChangedUntilTheLastReport() {
        TableCounters counters = new TableCounters("out");
        counters.row(A);
        counters.row(A);
        counters.row(B);
        counters.unrow(B);
        assertThat(counters.snapshot(true))
                .containsExactlyInAnyOrder(
                        new TableSnapshot("out", "db.a", 2, 0, null, null, false),
                        new TableSnapshot("out", "db.b", 0, 0, null, null, false));
        assertThat(counters.snapshot(true)).as("nothing changed").isEmpty();

        counters.row(A);
        counters.failed(B, "PF-SINK-0001", "duplicate key");
        assertThat(counters.snapshot(true))
                .containsExactlyInAnyOrder(
                        new TableSnapshot("out", "db.a", 3, 0, null, null, false),
                        new TableSnapshot("out", "db.b", 0, 1, "PF-SINK-0001", "duplicate key", false));

        counters.skipped(B, "read-only");
        assertThat(counters.snapshot(true))
                .as("the error before stays the reason")
                .containsExactly(new TableSnapshot("out", "db.b", 0, 1, "PF-SINK-0001", "duplicate key", true));
        assertThat(counters.snapshot(false))
                .as("the last report holds every table")
                .hasSize(2);
    }
}
