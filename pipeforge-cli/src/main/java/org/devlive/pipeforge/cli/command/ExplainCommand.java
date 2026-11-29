/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.cli.command;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.List;
import org.devlive.pipeforge.cli.BaseCommand;
import org.devlive.pipeforge.cli.ExitCode;
import org.devlive.pipeforge.cli.Failure;
import org.devlive.pipeforge.cli.Session;
import org.devlive.pipeforge.cli.report.ReportFormat;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.explain.ExplainDocument;
import org.devlive.pipeforge.core.explain.PlanExplainer;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.core.plan.PluginComponents;
import org.devlive.pipeforge.engine.api.RunAnalysis;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;

/**
 * {@code pipeforge explain}: the plan of a job, as the server's explain shows it; with {@code
 * --analyze}, the run analysis of a run on the server, as text or as an HTML report.
 */
@Command(name = "explain", mixinStandardHelpOptions = true, sortOptions = false)
public final class ExplainCommand extends BaseCommand {

    @Parameters(paramLabel = "<file|run>", descriptionKey = "explain.file")
    Path file;

    @Option(names = "--analyze", descriptionKey = "explain.analyze")
    boolean analyze;

    @Option(names = "--format", paramLabel = "<format>", descriptionKey = "explain.format", defaultValue = "text")
    String format = "text";

    @Option(
            names = {"-O", "--output-file"},
            paramLabel = "<file>",
            descriptionKey = "explain.output-file")
    @Nullable
    Path output;

    @Mixin
    JobOptions job = new JobOptions();

    /** The plan as a document and as text, as in the REST API. */
    public record Result(ExplainDocument plan, String text) {}

    @Override
    protected ExitCode execute(Session session) {
        String chosen = format.strip().toLowerCase(java.util.Locale.ROOT);
        if (analyze) {
            if (!chosen.equals("text") && !chosen.equals("html")) {
                throw new ParameterException(
                        spec.commandLine(), session.messages().get("explain.format.analyze", format));
            }
            String run = file.toString();
            if (chosen.equals("html")) {
                ReportFormat.HTML.write(session, run, output);
                return ExitCode.SUCCESS;
            }
            JsonNode json = session.client().analysis(run);
            String text = RunAnalysis.fromJson(json.toString()).text();
            session.print(json, text.endsWith("\n") ? text : text + "\n");
            return ExitCode.SUCCESS;
        }
        if (!chosen.equals("text") || output != null) {
            throw new ParameterException(spec.commandLine(), session.messages().get("explain.format.plan"));
        }
        Path path = JobFiles.expand(session, List.of(file)).get(0);
        PluginComponents[] components = new PluginComponents[1];
        try {
            JobPlan plan = job.plan(session, JobFiles.read(path), components);
            String text = PlanExplainer.text(plan);
            session.print(new Result(PlanExplainer.document(plan), text), text.endsWith("\n") ? text : text + "\n");
            return ExitCode.SUCCESS;
        } catch (PipeForgeException e) {
            throw new Failure(e, ExitCode.INVALID);
        } finally {
            if (components[0] != null) {
                components[0].close();
            }
        }
    }
}
