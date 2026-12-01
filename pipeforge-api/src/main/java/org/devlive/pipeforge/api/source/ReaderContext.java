/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.source;

import org.devlive.pipeforge.api.annotation.Stable;
import org.devlive.pipeforge.api.factory.JobContext;

/** What a reader can do: identify itself, ask for splits and talk to its enumerator. */
@Stable
public interface ReaderContext {

    JobContext job();

    /** Index of this reader among {@link #parallelism()} readers, from 0. */
    int subtaskIndex();

    int parallelism();

    /** Asks the enumerator for another split (pull mode: fast readers get more work). */
    void sendSplitRequest();

    void sendReaderEvent(ReaderEvent event);

    /**
     * Tells the engine that the reader read split {@code splitId} to its end, for the progress of the
     * job: the split counts as read at once. A reader that does not tell has its splits counted as
     * read when its task finishes. Call it once per split, after the split's last row was emitted.
     */
    default void splitFinished(String splitId) {}

    /** The class loader of the plugin. */
    ClassLoader classLoader();

    /**
     * Where the plugin gets its own threads, for example to fetch or write in the background. The
     * engine names them after the task, gives them the plugin's class loader, and interrupts them
     * when the task ends; a thread still alive after that is reported as leaked. An uncaught
     * exception in one of them fails the task. Threads started any other way are not stopped.
     */
    default java.util.concurrent.ThreadFactory threadFactory() {
        return java.util.concurrent.Executors.defaultThreadFactory();
    }

    /**
     * A directory on the local disk of this {@code reader} alone, for files it writes while it runs, such
     * as spilled rows or a local buffer before an upload. It is created on the first call and deleted
     * with everything in it when the task ends, so it holds nothing across restarts: what must
     * survive goes into the checkpoint state. The engine counts it, with the task logs, against the
     * disk quota of the job on the worker ({@code worker.disk.quota-per-job}); a job over it fails
     * with {@code PF-RES-0004}.
     *
     * @throws UnsupportedOperationException on an engine without local work directories
     */
    @org.devlive.pipeforge.api.annotation.Evolving
    default java.nio.file.Path workDirectory() {
        throw new UnsupportedOperationException("this engine gives no work directory");
    }

    /**
     * Reads a large value of a {@code BYTES} column to its end, the way the engine keeps large
     * values: up to {@code lob.inline-threshold} bytes a plain {@code byte[]}, above it a {@link
     * org.devlive.pipeforge.api.row.LobRef} spilled to the work directory, so that the value is
     * never in memory whole. The caller closes {@code content}. The engine counts the spilled bytes
     * against the disk quota of the job.
     *
     * @return a {@code byte[]} or a {@code LobRef}, to put into the row as it is
     * @throws org.devlive.pipeforge.common.error.PipeForgeException {@code PF-DATA-0007} for a value
     *     larger than {@code lob.max-bytes}, a bad row
     */
    @org.devlive.pipeforge.api.annotation.Evolving
    default Object largeObject(java.io.InputStream content) throws java.io.IOException {
        return lobReader().read(content);
    }

    /**
     * Reads a large value of a {@code STRING} or {@code JSON} column to its end, as {@link
     * #largeObject(java.io.InputStream)} does: a {@code String}, or a {@code LobRef} of its UTF-8
     * bytes.
     */
    @org.devlive.pipeforge.api.annotation.Evolving
    default Object largeObject(java.io.Reader content) throws java.io.IOException {
        return lobReader().read(content);
    }

    /**
     * How {@link #largeObject} keeps values: the engine's thresholds and the work directory; every
     * value in memory on an engine without large objects.
     */
    @org.devlive.pipeforge.api.annotation.Evolving
    default org.devlive.pipeforge.api.row.LobReader lobReader() {
        return org.devlive.pipeforge.api.row.LobReader.IN_MEMORY;
    }

    /**
     * Reports that the plugin left {@code table} out under {@code table.failure-policy: skip}, with
     * the error that made it: the run's metrics mark the table as skipped. Engines without table
     * metrics ignore it.
     */
    @org.devlive.pipeforge.api.annotation.Evolving
    default void reportTableSkipped(org.devlive.pipeforge.api.row.TableId table, Throwable error) {}

    /**
     * Where the plugin registers metrics of its own; the engine sums each over the parallel
     * instances of the node and shows it with the node's metrics. Engines without plugin metrics
     * count but report nothing.
     */
    @org.devlive.pipeforge.api.annotation.Evolving
    default org.devlive.pipeforge.api.metrics.MetricGroup metricGroup() {
        return org.devlive.pipeforge.api.metrics.MetricGroup.unregistered();
    }
}
