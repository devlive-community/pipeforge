/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.worker;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.devlive.pipeforge.api.source.PollStatus;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.engine.network.NetworkEnvironment;
import org.devlive.pipeforge.engine.network.NetworkEvent;
import org.devlive.pipeforge.engine.network.ResultPartitionId;
import org.devlive.pipeforge.engine.network.buffer.Buffer;
import org.devlive.pipeforge.engine.network.gate.InputGate;
import org.devlive.pipeforge.engine.network.row.RowCodec;
import org.devlive.pipeforge.engine.rpc.TaskDeployment;

/**
 * Where the first node of a chain without a source reads: the input of the task, decoded into
 * rows and handed to the node in the order they arrive. The input ends when every upstream
 * subpartition has ended.
 */
final class NetworkInput {

    /** How long one poll waits for a buffer before the task looks at its mail again. */
    static final Duration POLL = Duration.ofMillis(20);

    /** Takes a checkpoint once its barrier arrived on every channel; on the task thread. */
    interface Aligned {
        void aligned(NetworkEvent.CheckpointBarrier barrier, long alignmentNanos);
    }

    private final InputGate gate;
    private final RowCodec codec;
    private final String node;

    /** The checkpoint whose barriers are being aligned, or 0. */
    private long aligning;

    private NetworkEvent.@org.jspecify.annotations.Nullable CheckpointBarrier pending;
    private boolean[] arrived = new boolean[0];
    private long alignmentStart;
    /** Barriers up to this checkpoint are of checkpoints that ended: they are dropped. */
    private long done;

    /** A large value that arrived ahead of its row: a file of the task and its length. */
    private record Arrived(java.nio.file.Path file, long length) {}

    /** The large values that arrived and wait for their rows, by channel and number. */
    private final java.util.Map<Long, Arrived> lobs = new java.util.HashMap<>();

    /** The large values arriving over the network, chunk by chunk, by channel and number. */
    private final java.util.Map<Long, java.nio.channels.FileChannel> arriving = new java.util.HashMap<>();

    private final java.util.Map<Long, java.nio.file.Path> arrivingFiles = new java.util.HashMap<>();
    private final java.util.function.Supplier<java.nio.file.Path> exchange;
    private final java.util.function.Supplier<java.nio.file.Path> directory;

    /** For tests: no large values arrive. */
    NetworkInput(NetworkEnvironment network, TaskDeployment deployment, List<CatalogTable> tables) {
        this(
                network,
                deployment,
                tables,
                () -> {
                    throw new IllegalStateException("no exchange directory");
                },
                () -> {
                    throw new IllegalStateException("no work directory");
                });
    }

    /**
     * @param tables the tables the first node reads; the producer numbers them in the same order
     * @param exchange the run's exchange directory, where producers of this worker leave large values
     * @param directory the task's own directory, where large values that arrived are kept
     */
    NetworkInput(
            NetworkEnvironment network,
            TaskDeployment deployment,
            List<CatalogTable> tables,
            java.util.function.Supplier<java.nio.file.Path> exchange,
            java.util.function.Supplier<java.nio.file.Path> directory) {
        this.exchange = exchange;
        this.directory = directory;
        if (deployment.inputs().size() != 1) {
            throw PipeForgeException.of(ErrorCode.TOPOLOGY_UNSUPPORTED)
                    .param("node", deployment.chain().head().id())
                    .param("reason", "it reads " + deployment.inputs().size() + " inputs; one is supported")
                    .build();
        }
        this.node = deployment.chain().head().id();
        TaskDeployment.Input input = deployment.inputs().get(0);
        List<InputGate.ChannelSpec> channels = new ArrayList<>();
        for (TaskDeployment.Channel channel : input.channels()) {
            ResultPartitionId partition = new ResultPartitionId(
                    channel.producer().runId(),
                    channel.producer().vertexId(),
                    channel.producer().subtask(),
                    channel.producer().attempt(),
                    channel.outputIndex());
            channels.add(
                    new InputGate.ChannelSpec(partition, channel.subpartition(), address(channel.producerAddress())));
        }
        this.codec = NetworkOutput.codec(tables);
        this.gate = network.createInputGate(deployment.id() + " input " + input.index(), channels);
    }

    static @org.jspecify.annotations.Nullable InetSocketAddress address(
            @org.jspecify.annotations.Nullable String hostPort) {
        if (hostPort == null) {
            return null;
        }
        int colon = hostPort.lastIndexOf(':');
        if (colon < 0) {
            throw new IllegalArgumentException("a data address without a port: " + hostPort);
        }
        return new InetSocketAddress(hostPort.substring(0, colon), Integer.parseInt(hostPort.substring(colon + 1)));
    }

    /** Hands the rows of the next buffer to {@code next}; waits up to {@link #POLL} for one. */
    PollStatus poll(ChainOutput next) throws InterruptedException {
        return poll(next, (barrier, nanos) -> next.barrier(barrier));
    }

    /**
     * Hands the rows of the next buffer to {@code next}; waits up to {@link #POLL} for one. A
     * checkpoint barrier blocks its channel until the barrier arrived on every channel that has
     * not ended (protocol specification, section 3.3); then {@code aligned} takes the checkpoint.
     */
    PollStatus poll(ChainOutput next, Aligned aligned) throws InterruptedException {
        completeAlignment(aligned);
        InputGate.Next arrived = gate.next(POLL);
        if (arrived == null) {
            // a channel may have ended while the others waited at their barriers
            completeAlignment(aligned);
            return gate.isFinished() ? PollStatus.END_OF_INPUT : PollStatus.NOTHING_AVAILABLE;
        }
        Buffer buffer = arrived.buffer();
        try {
            if (buffer.isEvent()) {
                NetworkEvent event = NetworkEvent.fromBuffer(buffer);
                if (event instanceof NetworkEvent.CheckpointBarrier barrier) {
                    barrier(arrived.channel(), barrier);
                    completeAlignment(aligned);
                    return PollStatus.MORE_AVAILABLE;
                }
                if (event instanceof NetworkEvent.SchemaChange) {
                    throw PipeForgeException.of(ErrorCode.TOPOLOGY_UNSUPPORTED)
                            .param("node", node)
                            .param(
                                    "reason",
                                    "it received a schema change from another task, which this version"
                                            + " cannot apply")
                            .scope(ErrorScope.node(node))
                            .build();
                }
                // the end of a bounded input: the end of every channel follows
                return PollStatus.MORE_AVAILABLE;
            }
            if (buffer.kind() == Buffer.Kind.LOB_CHUNK) {
                chunk(arrived.channel(), buffer);
                return PollStatus.MORE_AVAILABLE;
            }
            int channel = arrived.channel();
            for (RowCodec.Decoded row : codec.decodeAll(buffer.content(), (seq, length, text) -> {
                Arrived value = lobs.remove(key(channel, seq));
                if (value == null) {
                    throw new IllegalArgumentException(
                            "large value " + seq + " of channel " + channel + " did not arrive before its row");
                }
                return org.devlive.pipeforge.api.row.LobRef.ofFile(value.file(), value.length(), text);
            })) {
                next.row(row.row());
            }
        } finally {
            buffer.recycle();
        }
        return PollStatus.MORE_AVAILABLE;
    }

    private static long key(int channel, int seq) {
        return ((long) channel << 32) | (seq & 0xFFFF_FFFFL);
    }

    /**
     * A chunk of a large value: from a producer of this worker the file it left in the exchange
     * directory, moved into the task's directory; from one over the network a piece, appended to
     * a file of the task until the last.
     */
    private void chunk(int channel, Buffer buffer) {
        org.devlive.pipeforge.engine.network.partition.LobChunks.Chunk chunk =
                org.devlive.pipeforge.engine.network.partition.LobChunks.parse(buffer.content());
        long key = key(channel, chunk.seq());
        try {
            if (chunk.file() != null) {
                java.nio.file.Path source = exchange.get().resolve(chunk.file());
                java.nio.file.Path target =
                        java.nio.file.Files.createDirectories(directory.get()).resolve(chunk.file());
                java.nio.file.Files.move(source, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                lobs.put(key, new Arrived(target, java.nio.file.Files.size(target)));
                return;
            }
            java.nio.channels.FileChannel file = arriving.get(key);
            if (file == null) {
                java.nio.file.Path created = java.nio.file.Files.createTempFile(
                        java.nio.file.Files.createDirectories(directory.get()), "lob-", ".bin");
                file = java.nio.channels.FileChannel.open(created, java.nio.file.StandardOpenOption.WRITE);
                arriving.put(key, file);
                arrivingFiles.put(key, created);
            }
            java.nio.ByteBuffer data = java.util.Objects.requireNonNull(chunk.data());
            while (data.hasRemaining()) {
                file.write(data);
            }
            if (chunk.last()) {
                long length = file.size();
                file.close();
                arriving.remove(key);
                lobs.put(key, new Arrived(java.util.Objects.requireNonNull(arrivingFiles.remove(key)), length));
            }
        } catch (java.io.IOException e) {
            throw PipeForgeException.of(ErrorCode.INTERNAL)
                    .param("detail", "cannot keep a large value that arrived: " + e.getMessage())
                    .cause(e)
                    .scope(ErrorScope.node(node))
                    .build();
        }
    }

    private void barrier(int channel, NetworkEvent.CheckpointBarrier barrier) {
        long id = barrier.checkpointId();
        if (id <= done || (aligning != 0 && id < aligning)) {
            // of a checkpoint that was given up, or older than the one aligning
            return;
        }
        if (id > aligning) {
            // a newer checkpoint: the older one was given up, its abort is still on its way
            unblockAll();
            aligning = id;
            pending = barrier;
            arrived = new boolean[gate.channels()];
            alignmentStart = System.nanoTime();
        }
        arrived[channel] = true;
        gate.block(channel);
    }

    private void completeAlignment(Aligned aligned) {
        NetworkEvent.CheckpointBarrier barrier = pending;
        if (barrier == null) {
            return;
        }
        for (int channel = 0; channel < arrived.length; channel++) {
            if (!arrived[channel] && !gate.isEnded(channel)) {
                return;
            }
        }
        long nanos = System.nanoTime() - alignmentStart;
        unblockAll();
        done = Math.max(done, aligning);
        aligning = 0;
        pending = null;
        aligned.aligned(barrier, nanos);
    }

    private void unblockAll() {
        for (int channel = 0; channel < gate.channels(); channel++) {
            gate.unblock(channel);
        }
    }

    /** Checkpoint {@code checkpointId} was given up: stop aligning it and drop its later barriers. */
    void abort(long checkpointId) {
        if (aligning == checkpointId) {
            unblockAll();
            aligning = 0;
            pending = null;
        }
        done = Math.max(done, checkpointId);
    }

    /** The checkpoint being aligned, or 0. */
    long aligning() {
        return aligning;
    }

    /** Bytes of the network buffers the input holds now. */
    long memoryBytes() {
        return gate.bytesInUse();
    }

    long bytesReceived() {
        return gate.metrics().bytes();
    }

    InputGate.Metrics metrics() {
        return gate.metrics();
    }

    void close() {
        gate.close();
        // values whose rows never came: the task's directory goes too, but not until the task ends
        for (java.nio.channels.FileChannel file : arriving.values()) {
            try {
                file.close();
            } catch (java.io.IOException e) {
                // deleted below
            }
        }
        arriving.clear();
        arrivingFiles.values().forEach(NetworkInput::delete);
        arrivingFiles.clear();
        lobs.values().forEach(value -> delete(value.file()));
        lobs.clear();
    }

    private static void delete(java.nio.file.Path file) {
        try {
            java.nio.file.Files.deleteIfExists(file);
        } catch (java.io.IOException e) {
            // the task's directory goes when the task ends
        }
    }
}
