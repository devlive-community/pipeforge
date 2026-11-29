/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.cli.report;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.devlive.pipeforge.cli.Messages;
import org.devlive.pipeforge.client.Run;
import org.devlive.pipeforge.client.RunAttempt;
import org.devlive.pipeforge.client.RunCheckpoint;
import org.devlive.pipeforge.client.Transition;
import org.devlive.pipeforge.core.dirty.DirtySample;
import org.devlive.pipeforge.engine.api.AnalyzeText;
import org.devlive.pipeforge.engine.api.Bottleneck;
import org.devlive.pipeforge.engine.api.EdgeMetrics;
import org.devlive.pipeforge.engine.api.JobMetrics;
import org.devlive.pipeforge.engine.api.NodeMetrics;
import org.devlive.pipeforge.engine.api.RunAnalysis;
import org.devlive.pipeforge.engine.api.RunAnalyzer;
import org.devlive.pipeforge.engine.api.SubtaskMetrics;
import org.jspecify.annotations.Nullable;

/**
 * A run report as one HTML file that opens offline: the styles are inline and take their colors,
 * radii and spacing from the design tokens of the Web UI (light, and dark where the system asks for
 * it); there are no scripts, images, fonts or links to other files. The text is in the language of
 * the command; numbers and times are written the same way in every language, so that reports of
 * two runs compare line by line.
 */
public final class HtmlReport {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.ROOT)
            .withZone(ZoneOffset.UTC);

    /** The layout of the report; every color and radius comes from a token. */
    private static final String LAYOUT =
            """
            *{box-sizing:border-box}
            body{margin:0;background:var(--pf-surface-2);color:var(--pf-fg);font:14px/1.5 ui-sans-serif,system-ui,-apple-system,"Segoe UI","PingFang SC","Microsoft YaHei",sans-serif}
            main{max-width:72rem;margin:0 auto;padding:2rem 1.25rem 3rem}
            header{display:flex;flex-wrap:wrap;align-items:baseline;gap:.75rem;margin-bottom:1.25rem}
            h1{margin:0;font-size:1.5rem;letter-spacing:-.02em}
            h2{margin:0 0 .75rem;font-size:1rem}
            .muted{color:var(--pf-fg-muted)}
            .mono{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:.85em}
            section{margin-top:1rem;padding:1rem 1.25rem;border:1px solid var(--pf-border);border-radius:var(--pf-radius-card);background:var(--pf-surface)}
            dl{display:grid;grid-template-columns:repeat(auto-fill,minmax(12rem,1fr));gap:.75rem 1.5rem;margin:0}
            dt{color:var(--pf-fg-muted);font-size:.8rem}
            dd{margin:0;font-variant-numeric:tabular-nums}
            .table{overflow-x:auto}
            table{width:100%;border-collapse:collapse}
            th,td{padding:.4rem .6rem;border-bottom:1px solid var(--pf-border);text-align:left;vertical-align:top}
            th{color:var(--pf-fg-muted);font-weight:600;font-size:.8rem}
            td.n{text-align:right;font-variant-numeric:tabular-nums;white-space:nowrap}
            th.n{text-align:right}
            .badge{display:inline-block;padding:.1rem .55rem;border-radius:var(--pf-radius-control);font-size:.8rem;font-weight:600;background:var(--pf-surface-3);color:var(--pf-fg)}
            .badge.ok{background:var(--pf-success-soft)}
            .badge.bad{background:var(--pf-danger-soft)}
            .badge.warn{background:var(--pf-warning-soft)}
            .badge.info{background:var(--pf-info-soft)}
            ul{margin:.25rem 0 0;padding-left:1.25rem}
            pre{margin:0;padding:.75rem;overflow-x:auto;border-radius:var(--pf-radius-control);background:var(--pf-code-bg);color:var(--pf-code-fg)}
            footer{margin-top:1.5rem;color:var(--pf-fg-subtle);font-size:.8rem}
            """;

    private final Messages messages;
    private final StringBuilder out = new StringBuilder();

    private HtmlReport(Messages messages) {
        this.messages = messages;
    }

    /** The report as an HTML document, ending with a line break. */
    public static String render(RunReport report, Messages messages, String cliVersion) {
        return new HtmlReport(messages).document(report, cliVersion);
    }

    /** The styles of the report: the design tokens, with the dark theme for a dark system. */
    static String styles() {
        String tokens;
        try (InputStream in = HtmlReport.class.getResourceAsStream("tokens.css")) {
            if (in == null) {
                throw new IllegalStateException("The design tokens are missing from the command");
            }
            tokens = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        // the Web UI switches to dark with a class; a report has no switch and follows the system
        int dark = tokens.indexOf(".dark {");
        if (dark >= 0) {
            int end = tokens.indexOf('}', dark);
            tokens = tokens.substring(0, dark) + "@media (prefers-color-scheme: dark) {\n:root {"
                    + tokens.substring(dark + ".dark {".length(), end + 1) + "\n}" + tokens.substring(end + 1);
        }
        // rules for both themes need the class no more
        tokens = tokens.replaceAll(",\\s*\\.dark\\b", "");
        return tokens.replaceAll("(?s)/\\*.*?\\*/\\s*", "").strip() + "\n" + LAYOUT;
    }

    private String t(String key, Object... arguments) {
        return messages.get("report." + key, arguments);
    }

    private String document(RunReport report, String cliVersion) {
        Run run = report.detail().run();
        RunAnalysis analysis = report.analysis();
        out.append("<!doctype html>\n<html lang=\"")
                .append(messages.language())
                .append("\">\n<head>\n<meta charset=\"utf-8\">\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
                .append("<title>")
                .append(escape(t("title", run.job(), run.id())))
                .append("</title>\n<style>\n")
                .append(styles())
                .append("</style>\n</head>\n<body>\n<main>\n");
        out.append("<header><h1>")
                .append(escape(t("heading", run.job())))
                .append("</h1><span class=\"badge ")
                .append(tone(run.status()))
                .append("\">")
                .append(escape(run.status()))
                .append("</span><span class=\"muted mono\">")
                .append(escape(run.id()))
                .append("</span></header>\n");
        summary(run, analysis, report);
        if (analysis != null) {
            bottleneck(analysis.bottleneck());
            nodes(analysis);
            chains(analysis.metrics());
            edges(analysis.metrics());
            dirty(analysis.metrics());
        }
        attempts(report.attempts());
        checkpoints(report.checkpoints());
        transitions(report.detail().transitions());
        out.append("<footer>")
                .append(escape(t("footer", cliVersion, TIME.format(report.generatedAt()), report.version())))
                .append("</footer>\n</main>\n</body>\n</html>\n");
        return out.toString();
    }

    private void summary(Run run, @Nullable RunAnalysis analysis, RunReport report) {
        Map<String, String> items = new LinkedHashMap<>();
        items.put(t("status"), run.status());
        items.put(t("submitted"), time(run.submittedAt()));
        items.put(t("started"), time(run.startedAt()));
        items.put(t("ended"), time(run.endedAt()));
        if (analysis != null) {
            JobMetrics m = analysis.metrics();
            items.put(t("duration"), duration(m.elapsedMs()));
            items.put(t("parallelism"), String.valueOf(m.parallelism()));
            items.put(t("rowsRead"), count(m.rowsRead()));
            items.put(t("rowsWritten"), count(m.rowsWritten()));
            items.put(t("rowsFiltered"), count(m.rowsFiltered()));
            items.put(t("rowsDirty"), count(m.rowsDirty()));
            items.put(t("rowsFailed"), count(m.rowsFailed()));
            items.put(t("reconcile"), m.reconciled() ? t("reconcileOk") : t("reconcileMismatch"));
            items.put(
                    t("readRate"),
                    t(
                            "rate",
                            rate(m.readRowsPerSecond().average()),
                            rate(m.readRowsPerSecond().peak())));
            items.put(
                    t("writeRate"),
                    t(
                            "rate",
                            rate(m.writeRowsPerSecond().average()),
                            rate(m.writeRowsPerSecond().peak())));
            items.put(t("exchanged"), bytes(m.exchangedBytes()));
        }
        items.put(t("attempts"), String.valueOf(Math.max(1, report.attempts().size())));
        items.put(t("checkpoints"), String.valueOf(report.checkpoints().size()));
        out.append("<section><h2>").append(escape(t("summary"))).append("</h2><dl>");
        items.forEach((label, value) -> out.append("<div><dt>")
                .append(escape(label))
                .append("</dt><dd>")
                .append(escape(value))
                .append("</dd></div>"));
        out.append("</dl>");
        if (run.error() != null) {
            out.append("<p><span class=\"badge bad mono\">")
                    .append(escape(run.error().code()))
                    .append("</span> ")
                    .append(escape(run.error().message()))
                    .append("</p>");
        }
        out.append("</section>\n");
    }

    private void bottleneck(Bottleneck bottleneck) {
        out.append("<section><h2>")
                .append(escape(t("bottleneck")))
                .append("</h2><p><span class=\"badge ")
                .append(bottleneck.kind() == Bottleneck.Kind.NONE ? "ok" : "warn")
                .append("\">")
                .append(bottleneck.kind().name())
                .append("</span>");
        if (bottleneck.node() != null) {
            out.append(" <span class=\"mono\">")
                    .append(escape(bottleneck.node()))
                    .append("</span>");
        }
        out.append("</p>");
        if (!bottleneck.evidence().isEmpty()) {
            out.append("<ul>");
            for (Bottleneck.Evidence evidence : bottleneck.evidence()) {
                out.append("<li>")
                        .append(escape(AnalyzeText.evidence(evidence)))
                        .append("</li>");
            }
            out.append("</ul>");
        }
        if (!bottleneck.advice().isEmpty()) {
            out.append("<p class=\"muted\">").append(escape(t("advice"))).append("</p><ul>");
            for (Bottleneck.Advice advice : bottleneck.advice()) {
                out.append("<li>")
                        .append(escape(advice.text()))
                        .append(" <span class=\"muted mono\">")
                        .append(escape(advice.code()))
                        .append("</span></li>");
            }
            out.append("</ul>");
        }
        out.append("</section>\n");
    }

    private void nodes(RunAnalysis analysis) {
        Map<String, RunAnalysis.NodeRate> rates = new LinkedHashMap<>();
        analysis.rates().forEach(r -> rates.put(r.node(), r));
        List<List<String>> rows = new ArrayList<>();
        for (NodeMetrics node : analysis.metrics().nodes()) {
            RunAnalysis.NodeRate rate = rates.get(node.node());
            rows.add(List.of(
                    node.node(),
                    node.kind(),
                    count(node.rowsIn()),
                    count(node.rowsOut()),
                    count(node.rowsFiltered()),
                    count(node.rowsDirty()),
                    rate == null ? "-" : rate(rate.rowsOutPerSecond()),
                    node.selfTimeRatio() < 0 ? "-" : percent(node.selfTimeRatio()),
                    bytes(node.bytesIn()),
                    bytes(node.bytesOut())));
        }
        table(
                "nodes",
                List.of(
                        "node",
                        "kind",
                        "rowsIn",
                        "rowsOut",
                        "filtered",
                        "dirty",
                        "rateOut",
                        "busy",
                        "bytesIn",
                        "bytesOut"),
                "ttnnnnnnnn",
                rows);
    }

    private void chains(JobMetrics metrics) {
        if (metrics.subtasks().isEmpty()) {
            return;
        }
        List<List<String>> rows = new ArrayList<>();
        for (SubtaskMetrics task : metrics.subtasks()) {
            long running = task.runningMs();
            rows.add(List.of(
                    task.vertex(),
                    "#" + task.subtask(),
                    task.worker(),
                    count(task.rowsIn()),
                    count(task.rowsOut()),
                    duration(running),
                    share(RunAnalyzer.busy(task), running),
                    share(task.idleMs(), running),
                    share(task.backpressuredMs(), running)));
        }
        table(
                "subtasks",
                List.of("chain", "subtask", "worker", "rowsIn", "rowsOut", "running", "busy", "idle", "backpressured"),
                "tttnnnnnn",
                rows);
    }

    private void edges(JobMetrics metrics) {
        if (metrics.edges().isEmpty()) {
            return;
        }
        List<List<String>> rows = new ArrayList<>();
        for (EdgeMetrics edge : metrics.edges()) {
            rows.add(List.of(
                    edge.source() + " → " + edge.target(),
                    bytes(edge.localBytes()),
                    bytes(edge.remoteBytes()),
                    duration(edge.creditWaitMs()),
                    String.valueOf(edge.queuedBuffers())));
        }
        table("edges", List.of("edge", "local", "remote", "creditWait", "queued"), "tnnnn", rows);
    }

    private void dirty(JobMetrics metrics) {
        if (metrics.dirtySamples().isEmpty()) {
            return;
        }
        List<List<String>> rows = new ArrayList<>();
        for (DirtySample sample : metrics.dirtySamples()) {
            rows.add(List.of(
                    sample.node(),
                    sample.table() == null ? "" : sample.table(),
                    sample.code(),
                    sample.message(),
                    sample.row()));
        }
        table("dirtyRows", List.of("node", "table", "code", "message", "row"), "ttttt", rows);
    }

    private void attempts(List<RunAttempt> attempts) {
        if (attempts.isEmpty()) {
            return;
        }
        List<List<String>> rows = new ArrayList<>();
        for (RunAttempt attempt : attempts) {
            rows.add(List.of(
                    "#" + attempt.attempt(),
                    attempt.status(),
                    time(attempt.startedAt()),
                    attempt.elapsedMs() == null ? "-" : duration(attempt.elapsedMs()),
                    attempt.rowsRead() == null ? "-" : count(attempt.rowsRead()),
                    attempt.rowsWritten() == null ? "-" : count(attempt.rowsWritten()),
                    attempt.error() == null
                            ? ""
                            : attempt.error().code() + " " + attempt.error().message()));
        }
        table(
                "attemptList",
                List.of("attempt", "status", "started", "duration", "rowsRead", "rowsWritten", "error"),
                "tttnnnt",
                rows);
    }

    private void checkpoints(List<RunCheckpoint> checkpoints) {
        if (checkpoints.isEmpty()) {
            return;
        }
        List<List<String>> rows = new ArrayList<>();
        for (RunCheckpoint checkpoint : checkpoints) {
            rows.add(List.of(
                    String.valueOf(checkpoint.id()),
                    checkpoint.type(),
                    checkpoint.status(),
                    time(checkpoint.triggeredAt()),
                    checkpoint.completedAt() == null
                            ? "-"
                            : duration(Duration.between(checkpoint.triggeredAt(), checkpoint.completedAt())
                                    .toMillis()),
                    checkpoint.sizeBytes() == null ? "-" : bytes(checkpoint.sizeBytes())));
        }
        table(
                "checkpointList",
                List.of("checkpoint", "type", "status", "triggered", "duration", "size"),
                "ttttnn",
                rows);
    }

    private void transitions(List<Transition> transitions) {
        if (transitions.isEmpty()) {
            return;
        }
        List<List<String>> rows = new ArrayList<>();
        for (Transition transition : transitions) {
            rows.add(List.of(
                    time(transition.at()),
                    (transition.from() == null ? "" : transition.from() + " → ") + transition.to(),
                    transition.reason() == null ? "" : transition.reason()));
        }
        table("transitions", List.of("at", "state", "reason"), "ttt", rows);
    }

    /**
     * A table with a heading.
     *
     * @param kinds one letter per column: {@code t} for text, {@code n} for a number, aligned right
     */
    private void table(String title, List<String> headers, String kinds, List<List<String>> rows) {
        out.append("<section><h2>").append(escape(t(title))).append("</h2><div class=\"table\"><table><thead><tr>");
        for (int i = 0; i < headers.size(); i++) {
            out.append(kinds.charAt(i) == 'n' ? "<th class=\"n\">" : "<th>")
                    .append(escape(t("column." + headers.get(i))))
                    .append("</th>");
        }
        out.append("</tr></thead><tbody>");
        for (List<String> row : rows) {
            out.append("<tr>");
            for (int i = 0; i < row.size(); i++) {
                boolean number = kinds.charAt(i) == 'n';
                out.append(number ? "<td class=\"n\">" : i == 0 ? "<td class=\"mono\">" : "<td>")
                        .append(escape(row.get(i)))
                        .append("</td>");
            }
            out.append("</tr>");
        }
        out.append("</tbody></table></div></section>\n");
    }

    static String tone(String status) {
        return switch (status) {
            case "SUCCESS" -> "ok";
            case "FAILED", "TIMEOUT", "LOST" -> "bad";
            case "CANCELLED", "PAUSED", "CANCELLING", "PAUSING" -> "warn";
            default -> "info";
        };
    }

    /** Text as HTML: the characters that open markup or attributes are escaped. */
    static String escape(@Nullable String text) {
        if (text == null) {
            return "";
        }
        StringBuilder escaped = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '<' -> escaped.append("&lt;");
                case '>' -> escaped.append("&gt;");
                case '&' -> escaped.append("&amp;");
                case '"' -> escaped.append("&quot;");
                case '\'' -> escaped.append("&#39;");
                default -> escaped.append(c);
            }
        }
        return escaped.toString();
    }

    static String time(@Nullable Instant at) {
        return at == null ? "-" : TIME.format(at);
    }

    static String count(long value) {
        return value < 0 ? "-" : String.format(Locale.ROOT, "%,d", value);
    }

    static String rate(double value) {
        return String.format(Locale.ROOT, "%,.0f", value);
    }

    static String percent(double share) {
        return String.format(Locale.ROOT, "%.0f%%", Math.min(1, Math.max(0, share)) * 100);
    }

    static String share(long part, long whole) {
        return whole <= 0 ? "-" : percent((double) part / whole);
    }

    static String duration(long ms) {
        if (ms < 1000) {
            return ms + " ms";
        }
        if (ms < 60_000) {
            return String.format(Locale.ROOT, "%.1f s", ms / 1000.0);
        }
        long seconds = ms / 1000;
        if (seconds < 3600) {
            return String.format(Locale.ROOT, "%d m %02d s", seconds / 60, seconds % 60);
        }
        return String.format(Locale.ROOT, "%d h %02d m", seconds / 3600, seconds % 3600 / 60);
    }

    /** Bytes in the largest binary unit below the value, one decimal. */
    static String bytes(long value) {
        if (value < 1024) {
            return value + " B";
        }
        String[] units = {"KiB", "MiB", "GiB", "TiB"};
        double size = value;
        int unit = -1;
        while (size >= 1024 && unit < units.length - 1) {
            size /= 1024;
            unit++;
        }
        return String.format(Locale.ROOT, "%.1f %s", size, units[unit]);
    }
}
