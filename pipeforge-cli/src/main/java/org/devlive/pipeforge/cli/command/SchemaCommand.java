/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.cli.command;

import java.nio.file.Path;
import java.util.List;
import org.devlive.pipeforge.cli.BaseCommand;
import org.devlive.pipeforge.cli.ExitCode;
import org.devlive.pipeforge.cli.Failure;
import org.devlive.pipeforge.cli.Session;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.explain.SchemaMappings;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.core.plan.PluginComponents;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;

/**
 * {@code pipeforge schema}: how the columns of a job's tables map from the sources to the sinks,
 * and the statements the sinks run to prepare their tables (unified schema design, section 11).
 * Both plan the job with the plugins of this command, as {@code explain} does.
 */
@Command(
        name = "schema",
        mixinStandardHelpOptions = true,
        subcommands = {SchemaCommand.Mapping.class, SchemaCommand.Ddl.class})
public final class SchemaCommand extends BaseCommand {

    /** Without a subcommand: the usage, exit code 2. */
    @Override
    protected ExitCode execute(Session session) {
        spec.commandLine().usage(session.err());
        return ExitCode.USAGE;
    }

    /** The tables of the plan of {@code file}, those named {@code table} when given. */
    static List<SchemaMappings.MappedTable> tables(Session session, JobOptions job, Path file, @Nullable String table) {
        Path path = JobFiles.expand(session, List.of(file)).get(0);
        PluginComponents[] components = new PluginComponents[1];
        try {
            JobPlan plan = job.plan(session, JobFiles.read(path), components);
            List<SchemaMappings.MappedTable> tables = SchemaMappings.of(plan, table);
            if (table != null && tables.isEmpty()) {
                throw new Failure(
                        PipeForgeException.of(org.devlive.pipeforge.common.error.ErrorCode.TABLE_NOT_FOUND)
                                .param("table", table)
                                .param("target", "the sinks of " + path.getFileName())
                                .build(),
                        ExitCode.NOT_FOUND);
            }
            return tables;
        } catch (PipeForgeException e) {
            throw new Failure(e, ExitCode.INVALID);
        } finally {
            if (components[0] != null) {
                components[0].close();
            }
        }
    }

    /** What {@code -o json} prints: the tables with their columns, statements and warnings. */
    public record Result(List<SchemaMappings.MappedTable> tables) {}

    /** {@code schema mapping -f <job> [--table <name>]}: every column from its source to its target. */
    @Command(name = "mapping", mixinStandardHelpOptions = true, sortOptions = false)
    public static final class Mapping extends BaseCommand {

        @Option(
                names = {"-f", "--file"},
                paramLabel = "<file>",
                required = true,
                descriptionKey = "schema.file")
        Path file;

        @Option(names = "--table", paramLabel = "<table>", descriptionKey = "schema.table")
        @Nullable
        String table;

        @Mixin
        JobOptions job = new JobOptions();

        @Override
        protected ExitCode execute(Session session) {
            List<SchemaMappings.MappedTable> tables = tables(session, job, file, table);
            session.print(new Result(tables), SchemaMappings.text(tables));
            return ExitCode.SUCCESS;
        }
    }

    /** {@code schema ddl -f <job> [--table <name>]}: the statements the sinks would run, not run. */
    @Command(name = "ddl", mixinStandardHelpOptions = true, sortOptions = false)
    public static final class Ddl extends BaseCommand {

        @Option(
                names = {"-f", "--file"},
                paramLabel = "<file>",
                required = true,
                descriptionKey = "schema.file")
        Path file;

        @Option(names = "--table", paramLabel = "<table>", descriptionKey = "schema.table")
        @Nullable
        String table;

        @Mixin
        JobOptions job = new JobOptions();

        @Override
        protected ExitCode execute(Session session) {
            List<SchemaMappings.MappedTable> tables = tables(session, job, file, table);
            session.print(new Result(tables), SchemaMappings.ddl(tables));
            return ExitCode.SUCCESS;
        }
    }
}
