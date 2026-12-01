/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.network;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.devlive.pipeforge.api.row.GenericRow;
import org.devlive.pipeforge.api.row.LobRef;
import org.devlive.pipeforge.engine.network.buffer.Buffer;
import org.devlive.pipeforge.engine.network.gate.InputGate;
import org.devlive.pipeforge.engine.network.partition.LobChunks;
import org.devlive.pipeforge.engine.network.partition.ResultPartition;
import org.devlive.pipeforge.engine.network.row.RowCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Large values between tasks (protocol 1.1, section 4.1): the producer leaves a file of its own in
 * the run's exchange directory and queues a chunk naming it ahead of the row; a consumer of the
 * same worker takes the file, one over the network gets the content in chunks of a buffer, each
 * for a credit; a consumer that speaks 1.0 is refused.
 */
class LobExchangeTest {

    @TempDir
    Path dir;

    final List<NetworkEnvironment> workers = new ArrayList<>();

    NetworkEnvironment worker(String id) {
        NetworkEnvironment environment = new NetworkEnvironment(id, "token", Exchange.options());
        environment.start("127.0.0.1", 0);
        workers.add(environment);
        return environment;
    }

    @AfterEach
    void stop() {
        workers.forEach(NetworkEnvironment::close);
    }

    /** A text value of {@code size} bytes in a file of the producer's task. */
    LobRef value(int size) throws Exception {
        Path file = Files.createDirectories(dir.resolve("task")).resolve("value.lob");
        Files.writeString(file, "v".repeat(size));
        return LobRef.ofFile(file, size, true);
    }

    /** Copies of the buffers of a gate up to the end of its partition, or with {@code keep} the buffers. */
    static List<Buffer> drain(InputGate input, boolean keep) throws InterruptedException {
        List<Buffer> buffers = new ArrayList<>();
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            InputGate.Next next = input.next(Duration.ofMillis(20));
            if (next == null) {
                if (input.isFinished()) {
                    return buffers;
                }
                continue;
            }
            Buffer buffer = next.buffer();
            if (keep) {
                buffers.add(buffer);
            } else {
                // a copy: the buffer goes back at once, and its credit with it
                byte[] bytes = new byte[buffer.size()];
                buffer.content().get(bytes);
                buffers.add(Buffer.unpooled(buffer.kind(), bytes));
                buffer.recycle();
            }
            if (buffer.isEvent() && NetworkEvent.fromBuffer(buffers.getLast()) instanceof NetworkEvent.EndOfPartition) {
                return buffers;
            }
        }
        throw new AssertionError("the partition did not end");
    }

    @Test
    void streamsALargeValueToAConsumerOverTheNetworkInChunks() throws Exception {
        NetworkEnvironment upstream = worker("worker-a");
        NetworkEnvironment downstream = worker("worker-b");
        Path exchange = dir.resolve("exchange");
        ResultPartitionId id = Exchange.partition("source");
        ResultPartition output = upstream.createPartition(id, 1, Exchange.codec(), () -> exchange);
        InputGate input =
                downstream.createInputGate("consumer", List.of(new InputGate.ChannelSpec(id, 0, upstream.address())));
        LobRef value = value(100_000);

        output.emit(0, GenericRow.of(Exchange.TABLE, 1L, value), null, () -> false);
        output.finish();
        List<Buffer> buffers = drain(input, false);

        ByteArrayOutputStream content = new ByteArrayOutputStream();
        int chunks = 0;
        RowCodec.Decoded row = null;
        for (Buffer buffer : buffers) {
            if (buffer.kind() == Buffer.Kind.LOB_CHUNK) {
                LobChunks.Chunk chunk = LobChunks.parse(buffer.content());
                assertThat(chunk.file()).as("never a file over the network").isNull();
                assertThat(chunk.seq()).isZero();
                assertThat(buffer.size()).isLessThanOrEqualTo(4096);
                var data = chunk.data();
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                content.write(bytes);
                chunks++;
                assertThat(chunk.last()).isEqualTo(content.size() == 100_000);
            } else if (buffer.kind() == Buffer.Kind.DATA) {
                assertThat(content.size())
                        .as("the content arrives before its row")
                        .isEqualTo(100_000);
                row = Exchange.codec().decode(buffer.content(), (seq, length, text) -> {
                    assertThat(length).isEqualTo(100_000);
                    assertThat(text).isTrue();
                    return LobRef.of(content.toByteArray(), true);
                });
            }
            buffer.recycle();
        }
        assertThat(chunks).as("a chunk per buffer").isGreaterThanOrEqualTo(25);
        assertThat(content.toString(StandardCharsets.UTF_8)).isEqualTo("v".repeat(100_000));
        assertThat(row).isNotNull();
        assertThat(((LobRef) row.row().get(1)).length()).isEqualTo(100_000);
        assertThat(output.lobBytes()).isEqualTo(100_000);
        Exchange.await(() -> listed(exchange).isEmpty(), "the file sent is deleted");
        assertThat(value.file()).as("the producer's own value is untouched").exists();
        input.close();
    }

    @Test
    void handsTheFileToAConsumerOfTheSameWorker() throws Exception {
        NetworkEnvironment worker = worker("worker-a");
        Path exchange = dir.resolve("exchange");
        ResultPartitionId id = Exchange.partition("source");
        ResultPartition output = worker.createPartition(id, 2, Exchange.codec(), () -> exchange);
        LobRef value = value(10_000);

        // a broadcast: each consumer gets a file of its own
        output.emit(0, GenericRow.of(Exchange.TABLE, 1L, value), null, () -> false);
        output.emit(1, GenericRow.of(Exchange.TABLE, 1L, value), null, () -> false);
        output.finish();
        assertThat(listed(exchange)).hasSize(2);
        for (int sub = 0; sub < 2; sub++) {
            InputGate input = worker.createInputGate("consumer", List.of(new InputGate.ChannelSpec(id, sub, null)));
            List<Buffer> buffers = drain(input, true);
            Buffer first = buffers.get(0);
            assertThat(first.kind()).isEqualTo(Buffer.Kind.LOB_CHUNK);
            LobChunks.Chunk chunk = LobChunks.parse(first.content());
            assertThat(chunk.file()).isNotNull();
            assertThat(chunk.last()).isTrue();
            Path file = exchange.resolve(chunk.file());
            assertThat(Files.readString(file)).isEqualTo("v".repeat(10_000));
            // the consumer moves it away; a chunk recycled before that deletes it
            Path taken = Files.move(file, dir.resolve("taken-" + sub));
            buffers.forEach(Buffer::recycle);
            assertThat(taken).exists();
            input.close();
        }
        assertThat(listed(exchange)).isEmpty();
        assertThat(value.file()).exists();
    }

    @Test
    void refusesToSendALargeValueToAConsumerOfProtocol10() throws Exception {
        NetworkEnvironment upstream = worker("worker-a");
        ResultPartitionId id = Exchange.partition("source");
        ResultPartition output = upstream.createPartition(id, 1, Exchange.codec(), () -> dir.resolve("exchange"));
        output.emit(0, GenericRow.of(Exchange.TABLE, 1L, value(10_000)), null, () -> false);
        output.finish();

        InetSocketAddress address = upstream.address();
        try (Socket old = new Socket(address.getAddress(), address.getPort())) {
            old.setSoTimeout(10_000);
            OutputStream out = old.getOutputStream();
            out.write(NettyExchangeTest.hello("token"));
            ByteBuf request = Unpooled.buffer();
            UUID channel = UUID.randomUUID();
            request.writeLong(channel.getMostSignificantBits()).writeLong(channel.getLeastSignificantBits());
            for (String text : new String[] {id.runId(), id.vertexId()}) {
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                request.writeByte(bytes.length).writeBytes(bytes);
            }
            // subtask, attempt, output, subpartition, credit
            request.writeByte(0).writeByte(0).writeByte(0).writeByte(0).writeByte(2);
            out.write(NettyExchangeTest.frame(request, 1));
            out.flush();
            InputStream in = old.getInputStream();
            byte[] header = new byte[8];
            String error = null;
            while (error == null && in.readNBytes(header, 0, 8) == 8) {
                int length = ((header[4] & 0xFF) << 24)
                        | ((header[5] & 0xFF) << 16)
                        | ((header[6] & 0xFF) << 8)
                        | (header[7] & 0xFF);
                byte[] payload = in.readNBytes(length);
                if (header[3] == 0x06) {
                    error = new String(payload, StandardCharsets.UTF_8);
                }
            }
            assertThat(error).contains("PF-CLUS-0007").contains("cannot receive large values");
        }
    }

    static List<Path> listed(Path directory) {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (var files = Files.list(directory)) {
            return files.toList();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
