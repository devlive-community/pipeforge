/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.network;

import static org.assertj.core.api.Assertions.assertThat;
import static org.devlive.pipeforge.engine.network.Exchange.codec;
import static org.devlive.pipeforge.engine.network.Exchange.partition;
import static org.devlive.pipeforge.engine.network.Exchange.row;

import org.devlive.pipeforge.engine.network.partition.ResultPartition;
import org.devlive.pipeforge.engine.network.partition.SubpartitionView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Where the rows of an output went: local and remote bytes, credit wait and queued buffers. */
class DeliveredTest {

    final NetworkEnvironment worker = new NetworkEnvironment("worker-a", "token", Exchange.options());

    @AfterEach
    void stop() {
        worker.close();
    }

    @Test
    void bytesAreLocalOrRemoteByTheirConsumerAndAddUpToWhatWasWritten() throws Exception {
        ResultPartition output = worker.createPartition(partition("source"), 3, codec());
        for (int i = 0; i < 30; i++) {
            output.emit(i % 3, row(7), null, () -> false);
        }
        output.flush();
        long third = output.metrics().bytes() / 3;
        assertThat(output.delivered())
                .as("local until a consumer asks for its subpartition")
                .isEqualTo(new ResultPartition.Delivered(output.metrics().bytes(), 0, 0, 3));

        output.createView(0, () -> {});
        SubpartitionView remote = output.createView(1, () -> {}, true);
        output.createView(2, () -> {}, true);
        ResultPartition.Delivered delivered = output.delivered();
        assertThat(delivered.localBytes()).isEqualTo(third);
        assertThat(delivered.remoteBytes()).isEqualTo(2 * third);
        assertThat(delivered.localBytes() + delivered.remoteBytes())
                .isEqualTo(output.metrics().bytes());
        assertThat(delivered.queuedBuffers()).isEqualTo(3);

        SubpartitionView.Delivery taken = remote.poll(true);
        assertThat(taken).isNotNull();
        taken.buffer().recycle();
        assertThat(output.delivered().queuedBuffers()).isEqualTo(2);
        assertThat(output.delivered().remoteBytes())
                .as("bytes count when written, not when taken")
                .isEqualTo(2 * third);
    }

    @Test
    void aReadyBufferWithoutCreditCountsAsCreditWait() throws Exception {
        ResultPartition output = worker.createPartition(partition("source"), 1, codec());
        output.emit(0, row(1), null, () -> false);
        output.flush();
        SubpartitionView view = output.createView(0, () -> {}, true);

        assertThat(view.poll(false)).as("no credit").isNull();
        Thread.sleep(30);
        assertThat(output.delivered().creditWaitNanos()).as("still waiting").isGreaterThanOrEqualTo(30_000_000L);
        SubpartitionView.Delivery delivery = view.poll(true);
        assertThat(delivery).isNotNull();
        delivery.buffer().recycle();
        long waited = output.delivered().creditWaitNanos();
        assertThat(waited).isGreaterThanOrEqualTo(30_000_000L);
        Thread.sleep(10);
        assertThat(output.delivered().creditWaitNanos())
                .as("the wait ended with the credit")
                .isEqualTo(waited);
    }

    @Test
    void aFinishedProducerWaitsUntilEveryConsumerAskedForItsRows() throws Exception {
        ResultPartition output = worker.createPartition(partition("source"), 2, codec());
        output.emit(0, row(1), null, () -> false);
        output.finish();
        java.util.concurrent.CompletableFuture<Void> waiting = java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                output.awaitConsumers(() -> false);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        output.createView(0, () -> {}, true);
        Thread.sleep(100);
        assertThat(waiting).as("one consumer is missing").isNotDone();
        output.createView(1, () -> {});
        waiting.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(output.delivered().remoteBytes()).isEqualTo(output.metrics().bytes());

        ResultPartition cancelled = worker.createPartition(partition("other"), 1, codec());
        cancelled.finish();
        cancelled.awaitConsumers(() -> true);
    }
}
