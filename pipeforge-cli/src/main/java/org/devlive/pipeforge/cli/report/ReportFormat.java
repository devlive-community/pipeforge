/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.cli.report;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;
import org.devlive.pipeforge.cli.Output;
import org.devlive.pipeforge.cli.Session;
import org.devlive.pipeforge.cli.command.VersionCommand;
import org.jspecify.annotations.Nullable;

/** The forms of a run report and where it goes: to a file, or to the standard output. */
public enum ReportFormat {
    HTML,
    JSON;

    /** {@code html} or {@code json}, in any case. */
    public static ReportFormat parse(String text) {
        return switch (text.strip().toLowerCase(Locale.ROOT)) {
            case "html" -> HTML;
            case "json" -> JSON;
            default -> throw new IllegalArgumentException("'" + text + "' is not html or json");
        };
    }

    /** The report of run {@code id} in this form. */
    public String render(Session session, String id) {
        RunReport report = RunReport.load(session.client(), id, Instant.now());
        return this == HTML
                ? HtmlReport.render(report, session.messages(), VersionCommand.version())
                : Output.render(report, Output.Format.JSON);
    }

    /** Writes the report of run {@code id} into {@code file}, or prints it without one. */
    public void write(Session session, String id, @Nullable Path file) {
        String text = render(session, id);
        if (file == null) {
            session.out().print(text);
            session.out().flush();
            return;
        }
        Path target = session.environment().workingDirectory().resolve(file).normalize();
        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(target, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write the report to " + target, e);
        }
        session.note(session.messages().get("report.written", target));
    }
}
