/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.cli.report;

import java.time.Instant;
import java.util.List;
import org.devlive.pipeforge.client.ApiException;
import org.devlive.pipeforge.client.PipeForgeClient;
import org.devlive.pipeforge.client.RunAttempt;
import org.devlive.pipeforge.client.RunCheckpoint;
import org.devlive.pipeforge.client.RunDetail;
import org.devlive.pipeforge.engine.api.RunAnalysis;
import org.jspecify.annotations.Nullable;

/**
 * Everything the server knows about one run, for {@code run report}: the run with its state
 * changes, its attempts, its checkpoints and the run analysis, which carries the metrics of the
 * nodes, tasks and edges. The JSON form of {@code run report} is this record.
 *
 * @param generatedAt when the report was made
 * @param analysis the run analysis, or {@code null} for a run that never ran
 */
public record RunReport(
        String version,
        Instant generatedAt,
        RunDetail detail,
        List<RunAttempt> attempts,
        List<RunCheckpoint> checkpoints,
        @Nullable RunAnalysis analysis) {

    /** The version of the JSON form. */
    public static final String VERSION = "1";

    public RunReport {
        attempts = List.copyOf(attempts);
        checkpoints = List.copyOf(checkpoints);
    }

    /** The report of run {@code id}, as the server has it now. */
    public static RunReport load(PipeForgeClient client, String id, Instant now) {
        RunDetail detail = client.run(id);
        RunAnalysis analysis = null;
        try {
            analysis = RunAnalysis.fromJson(client.analysis(id).toString());
        } catch (ApiException e) {
            if (e.status() != 404) {
                throw e;
            }
        }
        return new RunReport(VERSION, now, detail, client.attempts(id), client.checkpoints(id), analysis);
    }
}
