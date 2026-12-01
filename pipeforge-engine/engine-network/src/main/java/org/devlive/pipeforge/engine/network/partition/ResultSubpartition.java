/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.network.partition;

import java.util.ArrayDeque;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.engine.network.NetworkEvent;
import org.devlive.pipeforge.engine.network.buffer.Buffer;
import org.jspecify.annotations.Nullable;

/** The buffers of an output for one consumer subtask: finished ones in order and the one being filled. */
final class ResultSubpartition {

    private final ResultPartition parent;
    private final int index;
    private final ArrayDeque<Buffer> finished = new ArrayDeque<>();
    private @Nullable Buffer current;
    private int backlog;
    private boolean ended;
    private boolean consumed;
    private boolean released;
    private boolean counted;
    private @Nullable Runnable listener;
    /** Whether the consumer reads over the network; known once it asked for the subpartition. */
    private boolean remote;
    /** Time a data buffer waited for the credit of the consumer, and since when one waits now. */
    private long creditWaitNanos;

    private long waitingSince;
    /** The large value a remote consumer is being sent, chunk by chunk; guarded by this. */
    private java.io.@Nullable InputStream streaming;

    private int streamingSeq;

    ResultSubpartition(ResultPartition parent, int index) {
        this.parent = parent;
        this.index = index;
    }

    /** Appends a row's bytes to the current buffer if they fit; false when a new buffer is needed. */
    synchronized boolean append(org.devlive.pipeforge.engine.network.row.RowBuffer row) {
        Buffer buffer = current;
        if (buffer == null || buffer.size() + row.size() > buffer.capacity()) {
            return false;
        }
        row.copyTo(buffer.memory(), buffer.size());
        buffer.setSize(buffer.size() + row.size());
        return true;
    }

    /**
     * Starts a new current buffer, finishing the one before.
     *
     * @return false when the subpartition is released: its consumer is gone and the rows are dropped
     */
    boolean start(Buffer buffer) {
        Runnable notify;
        synchronized (this) {
            if (released) {
                buffer.recycle();
                return false;
            }
            notify = finishCurrent();
            current = buffer;
        }
        run(notify);
        return true;
    }

    /** Adds a finished buffer (an event, or an oversized row) after the current one. */
    void add(Buffer buffer) {
        Runnable notify;
        synchronized (this) {
            if (released) {
                buffer.recycle();
                return;
            }
            finishCurrent();
            finished.add(buffer);
            if (!buffer.isEvent()) {
                backlog++;
            } else if (NetworkEvent.fromBuffer(buffer) instanceof NetworkEvent.EndOfPartition) {
                ended = true;
            }
            notify = listener;
        }
        run(notify);
    }

    /** Makes a current buffer with content available to the consumer. */
    void flush() {
        Runnable notify;
        synchronized (this) {
            notify = finishCurrent();
        }
        run(notify);
    }

    private @Nullable Runnable finishCurrent() {
        Buffer buffer = current;
        if (buffer == null || buffer.size() == 0) {
            return null;
        }
        current = null;
        finished.add(buffer);
        backlog++;
        return listener;
    }

    /** Whether its consumer asked for it, or it needs none any more. */
    synchronized boolean hasConsumer() {
        return listener != null || released || consumed;
    }

    int index() {
        return index;
    }

    synchronized boolean hasCurrent() {
        return current != null;
    }

    synchronized boolean isEnded() {
        return ended;
    }

    synchronized boolean isDone() {
        return consumed || released;
    }

    SubpartitionView view(Runnable available, boolean overNetwork) {
        synchronized (this) {
            if (listener != null || released || consumed) {
                throw new IllegalStateException("subpartition " + index + " of " + parent.id() + " is read already");
            }
            listener = available;
            remote = overNetwork;
        }
        parent.consumerArrived();
        View view = new View();
        if (backlogOrEvents()) {
            available.run();
        }
        return view;
    }

    private synchronized boolean backlogOrEvents() {
        return !finished.isEmpty();
    }

    /**
     * The bytes written for this subpartition as local or remote by its consumer (local until the
     * consumer asked for it), the time ready buffers waited for credit and the buffers waiting now.
     */
    synchronized ResultPartition.Delivered delivered(long bytes, long now) {
        long waiting = waitingSince == 0 ? 0 : now - waitingSince;
        return new ResultPartition.Delivered(
                remote ? 0 : bytes, remote ? bytes : 0, creditWaitNanos + waiting, backlog);
    }

    /** Drops all buffers; nothing is kept from now on. */
    void release() {
        synchronized (this) {
            if (released) {
                return;
            }
            released = true;
            finished.forEach(Buffer::recycle);
            finished.clear();
            closeStreaming();
            if (current != null) {
                current.recycle();
                current = null;
            }
            backlog = 0;
        }
        countDone();
    }

    /** Tells the partition once that this subpartition needs nothing more. */
    private void countDone() {
        synchronized (this) {
            if (counted) {
                return;
            }
            counted = true;
        }
        parent.subpartitionDone();
    }

    private synchronized void closeStreaming() {
        java.io.InputStream open = streaming;
        streaming = null;
        if (open != null) {
            try {
                open.close();
            } catch (java.io.IOException e) {
                // the file goes with the buffer that names it
            }
        }
    }

    /**
     * The next chunk of the large value at the head, for a consumer over the network: the head
     * names a file, whose content goes in chunks of a buffer each; the last takes the head off and
     * deletes the file. Called holding this.
     */
    private synchronized SubpartitionView.Delivery chunk(Buffer head) throws java.io.IOException {
        if (streaming == null) {
            LobChunks.Chunk chunk = LobChunks.parse(head.content());
            streamingSeq = chunk.seq();
            streaming = java.nio.file.Files.newInputStream(
                    parent.exchangeDirectory().resolve(java.util.Objects.requireNonNull(chunk.file())));
        }
        byte[] data = new byte[Math.max(1, parent.bufferSize() - LobChunks.OVERHEAD)];
        int read = java.util.Objects.requireNonNull(streaming).readNBytes(data, 0, data.length);
        boolean last = read < data.length;
        Buffer piece = LobChunks.data(streamingSeq, last, data, read);
        if (!last) {
            return new SubpartitionView.Delivery(piece, backlog, false);
        }
        closeStreaming();
        finished.poll();
        head.recycle();
        backlog--;
        boolean end = ended && finished.isEmpty();
        if (end) {
            consumed = true;
        }
        return new SubpartitionView.Delivery(piece, backlog, end);
    }

    private static void run(@Nullable Runnable listener) {
        if (listener != null) {
            listener.run();
        }
    }

    private final class View implements SubpartitionView {
        @Override
        public @Nullable Delivery poll(boolean data) {
            Delivery delivery;
            Exception failed = null;
            synchronized (ResultSubpartition.this) {
                Buffer head = finished.peek();
                if (head == null || (!head.isEvent() && !data)) {
                    if (head != null && waitingSince == 0) {
                        // a data buffer is ready but the consumer has no credit for it
                        waitingSince = System.nanoTime();
                    }
                    return null;
                }
                if (!head.isEvent() && waitingSince != 0) {
                    creditWaitNanos += System.nanoTime() - waitingSince;
                    waitingSince = 0;
                }
                if (remote && head.kind() == Buffer.Kind.LOB_CHUNK) {
                    try {
                        delivery = chunk(head);
                    } catch (java.io.IOException | RuntimeException e) {
                        delivery = null;
                        failed = e;
                    }
                } else {
                    finished.poll();
                    if (!head.isEvent()) {
                        backlog--;
                    }
                    boolean last = ended && finished.isEmpty();
                    if (last) {
                        consumed = true;
                    }
                    delivery = new Delivery(head, backlog, last);
                }
            }
            if (failed != null) {
                parent.fail(PipeForgeException.of(ErrorCode.INTERNAL)
                        .param("detail", "cannot send a large value over the network: " + failed.getMessage())
                        .cause(failed)
                        .build());
                return null;
            }
            if (delivery != null && delivery.last()) {
                countDone();
            }
            return delivery;
        }

        @Override
        public int backlog() {
            synchronized (ResultSubpartition.this) {
                return backlog;
            }
        }

        @Override
        public void release() {
            ResultSubpartition.this.release();
        }

        @Override
        public ResultPartition partition() {
            return parent;
        }
    }
}
