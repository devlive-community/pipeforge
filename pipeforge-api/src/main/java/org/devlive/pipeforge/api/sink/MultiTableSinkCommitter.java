/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.sink;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.row.TableId;

/**
 * Commits what a {@link MultiTableSinkWriter} prepared with the committer of its table writers:
 * every committable of every table, and returns those to retry with their tables.
 */
@Evolving
public final class MultiTableSinkCommitter<CommT> implements SinkCommitter<TableCommittables<CommT>> {

    private final SinkCommitter<CommT> inner;

    public MultiTableSinkCommitter(SinkCommitter<CommT> inner) {
        this.inner = inner;
    }

    @Override
    public List<TableCommittables<CommT>> commit(List<TableCommittables<CommT>> committables) throws Exception {
        List<TableCommittables<CommT>> retry = new ArrayList<>();
        for (TableCommittables<CommT> prepared : committables) {
            Map<TableId, List<CommT>> left = new LinkedHashMap<>();
            for (Map.Entry<TableId, List<CommT>> table : prepared.byTable().entrySet()) {
                List<CommT> failed = inner.commit(table.getValue());
                if (!failed.isEmpty()) {
                    left.put(table.getKey(), failed);
                }
            }
            if (!left.isEmpty()) {
                retry.add(new TableCommittables<>(left));
            }
        }
        return retry;
    }

    @Override
    public void abort(List<TableCommittables<CommT>> committables) throws Exception {
        List<CommT> all = new ArrayList<>();
        committables.forEach(c -> all.addAll(c.all()));
        inner.abort(all);
    }
}
