/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.rpc;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorKind;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.common.error.RemoteCause;
import org.devlive.pipeforge.engine.rpc.proto.ErrorInfo;
import org.devlive.pipeforge.engine.rpc.proto.OperatorMetrics;
import org.devlive.pipeforge.engine.rpc.proto.TaskMetrics;
import org.devlive.pipeforge.engine.rpc.proto.Versioned;

/**
 * Converts between the engine's own types and the messages of protocol v1 (package {@code
 * pipeforge.rpc.v1}). The engine works with its own types; only the gRPC transport sees the
 * messages.
 */
public final class ProtoMapping {

    /** The characters a vertex ID may use, so that the text form of an attempt ID stays unambiguous. */
    public static final Pattern VERTEX_ID = Pattern.compile("[A-Za-z0-9_.-]+");

    private ProtoMapping() {}

    // ----------------------------------------------------------------------------- attempts

    /**
     * The attempt as a message.
     *
     * @throws IllegalArgumentException if the vertex ID has characters other than {@link #VERTEX_ID}
     */
    public static org.devlive.pipeforge.engine.rpc.proto.ExecutionAttemptId toProto(ExecutionAttemptId id) {
        if (!VERTEX_ID.matcher(id.vertexId()).matches()) {
            throw new IllegalArgumentException("Vertex ID '" + id.vertexId() + "' may only use " + VERTEX_ID);
        }
        return org.devlive.pipeforge.engine.rpc.proto.ExecutionAttemptId.newBuilder()
                .setRunId(id.runId())
                .setVertexId(id.vertexId())
                .setSubtask(id.subtask())
                .setAttempt(id.attempt())
                .build();
    }

    public static org.devlive.pipeforge.engine.rpc.proto.LogChunk toProto(LogChunk chunk) {
        return org.devlive.pipeforge.engine.rpc.proto.LogChunk.newBuilder()
                .setOffset(chunk.offset())
                .setData(com.google.protobuf.ByteString.copyFromUtf8(chunk.text()))
                .setEof(chunk.eof())
                .build();
    }

    public static LogChunk fromProto(org.devlive.pipeforge.engine.rpc.proto.LogChunk chunk) {
        return new LogChunk(chunk.getOffset(), chunk.getData().toStringUtf8(), chunk.getEof());
    }

    public static LogQuery fromProto(org.devlive.pipeforge.engine.rpc.proto.ReadLogRequest request) {
        return new LogQuery(
                request.getOffset(),
                request.getMaxBytes(),
                request.getContains(),
                request.getMinLevel(),
                request.getFollow());
    }

    public static ExecutionAttemptId fromProto(org.devlive.pipeforge.engine.rpc.proto.ExecutionAttemptId id) {
        return new ExecutionAttemptId(id.getRunId(), id.getVertexId(), id.getSubtask(), id.getAttempt());
    }

    // ----------------------------------------------------------------------------- task state

    public static org.devlive.pipeforge.engine.rpc.proto.TaskState toProto(TaskState state) {
        return switch (state) {
            case DEPLOYING -> org.devlive.pipeforge.engine.rpc.proto.TaskState.TASK_STATE_DEPLOYING;
            case RUNNING -> org.devlive.pipeforge.engine.rpc.proto.TaskState.TASK_STATE_RUNNING;
            case FINISHED -> org.devlive.pipeforge.engine.rpc.proto.TaskState.TASK_STATE_FINISHED;
            case FAILED -> org.devlive.pipeforge.engine.rpc.proto.TaskState.TASK_STATE_FAILED;
            case CANCELED -> org.devlive.pipeforge.engine.rpc.proto.TaskState.TASK_STATE_CANCELED;
        };
    }

    /**
     * The state of a message.
     *
     * @throws IllegalArgumentException for an unset or unknown state (from a newer minor version)
     */
    public static TaskState fromProto(org.devlive.pipeforge.engine.rpc.proto.TaskState state) {
        return switch (state) {
            case TASK_STATE_DEPLOYING -> TaskState.DEPLOYING;
            case TASK_STATE_RUNNING -> TaskState.RUNNING;
            case TASK_STATE_FINISHED -> TaskState.FINISHED;
            case TASK_STATE_FAILED -> TaskState.FAILED;
            case TASK_STATE_CANCELED -> TaskState.CANCELED;
            case TASK_STATE_UNSPECIFIED, UNRECOGNIZED -> throw new IllegalArgumentException(
                    "Unknown task state " + state);
        };
    }

    // ----------------------------------------------------------------------------- plugin values

    public static Versioned toProto(SerializedValue value) {
        return Versioned.newBuilder()
                .setVersion(value.version())
                .setData(com.google.protobuf.ByteString.copyFrom(value.bytes()))
                .build();
    }

    public static SerializedValue fromProto(Versioned value) {
        return new SerializedValue(value.getVersion(), value.getData().toByteArray());
    }

    // ----------------------------------------------------------------------------- checkpoints

    public static org.devlive.pipeforge.engine.rpc.proto.CheckpointType toProto(CheckpointType type) {
        return switch (type) {
            case CHECKPOINT -> org.devlive.pipeforge.engine.rpc.proto.CheckpointType.CHECKPOINT_TYPE_CHECKPOINT;
            case SAVEPOINT -> org.devlive.pipeforge.engine.rpc.proto.CheckpointType.CHECKPOINT_TYPE_SAVEPOINT;
        };
    }

    public static CheckpointType fromProto(org.devlive.pipeforge.engine.rpc.proto.CheckpointType type) {
        return switch (type) {
            case CHECKPOINT_TYPE_CHECKPOINT -> CheckpointType.CHECKPOINT;
            case CHECKPOINT_TYPE_SAVEPOINT -> CheckpointType.SAVEPOINT;
            case CHECKPOINT_TYPE_UNSPECIFIED, UNRECOGNIZED -> throw new IllegalArgumentException(
                    "Unknown checkpoint type " + type);
        };
    }

    public static org.devlive.pipeforge.engine.rpc.proto.StateHandle toProto(StateHandle handle) {
        var proto = org.devlive.pipeforge.engine.rpc.proto.StateHandle.newBuilder()
                .setNodeId(handle.nodeId())
                .setOperatorKind(handle.operatorKind())
                .setSerializerVersion(handle.serializerVersion())
                .setSize(handle.size())
                .setCrc32C(handle.crc32c());
        switch (handle.location()) {
            case StateHandle.Inline inline -> proto.setInline(com.google.protobuf.ByteString.copyFrom(inline.bytes()));
            case StateHandle.File file -> proto.setFile(file.path());
        }
        return proto.build();
    }

    public static StateHandle fromProto(org.devlive.pipeforge.engine.rpc.proto.StateHandle handle) {
        StateHandle.Location location =
                switch (handle.getLocationCase()) {
                    case INLINE -> new StateHandle.Inline(handle.getInline().toByteArray());
                    case FILE -> new StateHandle.File(handle.getFile());
                    case LOCATION_NOT_SET -> throw new IllegalArgumentException(
                            "The state of node '" + handle.getNodeId() + "' has neither inline bytes nor a file");
                };
        return new StateHandle(
                handle.getNodeId(),
                handle.getOperatorKind(),
                handle.getSerializerVersion(),
                location,
                handle.getSize(),
                handle.getCrc32C());
    }

    public static org.devlive.pipeforge.engine.rpc.proto.CheckpointTaskMetrics toProto(CheckpointTaskMetrics metrics) {
        return org.devlive.pipeforge.engine.rpc.proto.CheckpointTaskMetrics.newBuilder()
                .setSyncMs(metrics.syncMs())
                .setAsyncMs(metrics.asyncMs())
                .setAlignmentMs(metrics.alignmentMs())
                .setStateBytes(metrics.stateBytes())
                .build();
    }

    public static CheckpointTaskMetrics fromProto(
            org.devlive.pipeforge.engine.rpc.proto.CheckpointTaskMetrics metrics) {
        return new CheckpointTaskMetrics(
                metrics.getSyncMs(), metrics.getAsyncMs(), metrics.getAlignmentMs(), metrics.getStateBytes());
    }

    public static org.devlive.pipeforge.engine.rpc.proto.TriggerCheckpointRequest.Builder toProto(
            CheckpointTrigger trigger) {
        return org.devlive.pipeforge.engine.rpc.proto.TriggerCheckpointRequest.newBuilder()
                .setTask(toProto(trigger.task()))
                .setCheckpointId(trigger.checkpointId())
                .setType(toProto(trigger.type()))
                .setTimestampMs(trigger.timestampMs())
                .setStop(trigger.stop());
    }

    public static CheckpointTrigger fromProto(org.devlive.pipeforge.engine.rpc.proto.TriggerCheckpointRequest request) {
        return new CheckpointTrigger(
                fromProto(request.getTask()),
                request.getCheckpointId(),
                fromProto(request.getType()),
                request.getTimestampMs(),
                request.getStop());
    }

    public static org.devlive.pipeforge.engine.rpc.proto.AcknowledgeCheckpointRequest.Builder toProto(
            CheckpointAck ack) {
        var proto = org.devlive.pipeforge.engine.rpc.proto.AcknowledgeCheckpointRequest.newBuilder()
                .setTask(toProto(ack.task()))
                .setCheckpointId(ack.checkpointId())
                .setMetrics(toProto(ack.metrics()));
        ack.states().forEach(state -> proto.addStates(toProto(state)));
        return proto;
    }

    public static CheckpointAck fromProto(org.devlive.pipeforge.engine.rpc.proto.AcknowledgeCheckpointRequest request) {
        List<StateHandle> states = new ArrayList<>();
        request.getStatesList().forEach(state -> states.add(fromProto(state)));
        return new CheckpointAck(
                fromProto(request.getTask()), request.getCheckpointId(), states, fromProto(request.getMetrics()));
    }

    /**
     * The states a task restores, per node in the order given; a node without states (its splits
     * went back to the enumerator) is kept as an empty list.
     */
    public static org.devlive.pipeforge.engine.rpc.proto.TaskRestore toProtoRestore(
            Map<String, List<StateHandle>> states) {
        var proto = org.devlive.pipeforge.engine.rpc.proto.TaskRestore.newBuilder();
        states.forEach((node, handles) -> {
            var restore = org.devlive.pipeforge.engine.rpc.proto.NodeRestore.newBuilder()
                    .setNodeId(node);
            handles.forEach(h -> restore.addStates(toProto(h)));
            proto.addNodes(restore);
        });
        return proto.build();
    }

    public static Map<String, List<StateHandle>> fromProto(org.devlive.pipeforge.engine.rpc.proto.TaskRestore restore) {
        Map<String, List<StateHandle>> states = new java.util.LinkedHashMap<>();
        for (var node : restore.getNodesList()) {
            List<StateHandle> handles = new ArrayList<>();
            node.getStatesList().forEach(h -> handles.add(fromProto(h)));
            if (states.put(node.getNodeId(), List.copyOf(handles)) != null) {
                throw new IllegalArgumentException("The restore lists node '" + node.getNodeId() + "' twice");
            }
        }
        return states;
    }

    // ----------------------------------------------------------------------------- settings

    /** The settings as a message; limits this engine version does not set yet are 0 (the default). */
    public static org.devlive.pipeforge.engine.rpc.proto.TaskSettings toProto(TaskSettings settings) {
        return org.devlive.pipeforge.engine.rpc.proto.TaskSettings.newBuilder()
                .setAsyncWriteBuffer(settings.asyncWriteBuffer())
                .setWriteBatchSize(settings.writeBatchSize())
                .setWriteQueueCapacity(settings.writeQueueCapacity())
                .setCancelTimeoutMs(settings.cancelTimeout().toMillis())
                .setMetricsIntervalMs(settings.metricsInterval().toMillis())
                .setSkipDirtyRows(settings.skipDirtyRows())
                .build();
    }

    public static TaskSettings fromProto(org.devlive.pipeforge.engine.rpc.proto.TaskSettings settings) {
        return new TaskSettings(
                settings.getAsyncWriteBuffer(),
                settings.getWriteBatchSize(),
                settings.getWriteQueueCapacity(),
                Duration.ofMillis(settings.getCancelTimeoutMs()),
                Duration.ofMillis(settings.getMetricsIntervalMs()),
                settings.getSkipDirtyRows());
    }

    // ----------------------------------------------------------------------------- metrics

    public static TaskMetrics toProto(TaskMetricsSnapshot metrics) {
        TaskMetrics.Builder builder = TaskMetrics.newBuilder()
                .setRunningNanos(metrics.runningNanos())
                .setIdleNanos(metrics.idleNanos())
                .setReaderWaitNanos(metrics.readerWaitNanos())
                .setWriterWaitNanos(metrics.writerWaitNanos())
                .setBackPressuredNanos(metrics.backpressuredNanos())
                .setBytesOut(metrics.bytesSent())
                .setBytesIn(metrics.bytesReceived())
                .setQueueDepth(metrics.queueDepth())
                .setQueueCapacity(metrics.queueCapacity())
                .setMemoryBytes(metrics.memoryBytes())
                .setThrottleWaitNanos(metrics.throttleWaitNanos());
        metrics.dirtySamples().forEach(sample -> builder.addDirtySamples(toProto(sample)));
        for (OutputSnapshot output : metrics.outputs()) {
            builder.addOutputs(org.devlive.pipeforge.engine.rpc.proto.EdgeMetrics.newBuilder()
                    .setOutputIndex(output.index())
                    .setLocalBytes(output.localBytes())
                    .setRemoteBytes(output.remoteBytes())
                    .setCreditWaitNanos(output.creditWaitNanos())
                    .setQueuedBuffers(output.queuedBuffers()));
        }
        for (TableSnapshot table : metrics.tables()) {
            builder.addTables(toProto(table));
        }
        for (OperatorSnapshot operator : metrics.operators()) {
            builder.addOperators(OperatorMetrics.newBuilder()
                    .setNodeId(operator.node())
                    .setRowsIn(operator.rowsIn())
                    .setRowsOut(operator.rowsOut())
                    .setRowsFiltered(operator.rowsFiltered())
                    .setRowsExpanded(operator.rowsExpanded())
                    .setRowsDirty(operator.rowsDirty())
                    .setSelfTimeNanos(operator.selfTimeNanos())
                    .putAllCounters(operator.counters()));
        }
        return builder.build();
    }

    /** A table of a task; the state says only whether the task skipped it. */
    public static org.devlive.pipeforge.engine.rpc.proto.TableMetrics toProto(TableSnapshot table) {
        var builder = org.devlive.pipeforge.engine.rpc.proto.TableMetrics.newBuilder()
                .setNodeId(table.node())
                .setTable(table.table())
                .setRows(table.rows())
                .setFailedBatches(table.failedBatches())
                .setState(
                        table.skipped()
                                ? org.devlive.pipeforge.engine.rpc.proto.TableState.TABLE_STATE_SKIPPED
                                : org.devlive.pipeforge.engine.rpc.proto.TableState.TABLE_STATE_UNSPECIFIED);
        if (table.errorCode() != null || table.errorMessage() != null) {
            builder.setLastError(org.devlive.pipeforge.engine.rpc.proto.ErrorInfo.newBuilder()
                    .setCode(table.errorCode() == null ? "" : table.errorCode())
                    .setMessage(table.errorMessage() == null ? "" : table.errorMessage()));
        }
        return builder.build();
    }

    /** A table of a job, summed over its tasks. */
    public static org.devlive.pipeforge.engine.rpc.proto.TableMetrics toProto(
            org.devlive.pipeforge.engine.api.TableMetrics table) {
        var builder = org.devlive.pipeforge.engine.rpc.proto.TableMetrics.newBuilder()
                .setNodeId(table.node())
                .setTable(table.table())
                .setRows(table.rows())
                .setRowsPerSecond(table.rowsPerSecond())
                .setFailedBatches(table.failedBatches())
                .setState(
                        switch (table.state()) {
                            case WAITING -> org.devlive.pipeforge.engine.rpc.proto.TableState.TABLE_STATE_WAITING;
                            case RUNNING -> org.devlive.pipeforge.engine.rpc.proto.TableState.TABLE_STATE_RUNNING;
                            case FINISHED -> org.devlive.pipeforge.engine.rpc.proto.TableState.TABLE_STATE_FINISHED;
                            case FAILED -> org.devlive.pipeforge.engine.rpc.proto.TableState.TABLE_STATE_FAILED;
                            case SKIPPED -> org.devlive.pipeforge.engine.rpc.proto.TableState.TABLE_STATE_SKIPPED;
                        });
        if (table.errorCode() != null || table.errorMessage() != null) {
            builder.setLastError(org.devlive.pipeforge.engine.rpc.proto.ErrorInfo.newBuilder()
                    .setCode(table.errorCode() == null ? "" : table.errorCode())
                    .setMessage(table.errorMessage() == null ? "" : table.errorMessage()));
        }
        return builder.build();
    }

    /** A table of a job as {@link #toProto(org.devlive.pipeforge.engine.api.TableMetrics)} sent it. */
    public static org.devlive.pipeforge.engine.api.TableMetrics jobTable(
            org.devlive.pipeforge.engine.rpc.proto.TableMetrics table) {
        String code = table.hasLastError() ? table.getLastError().getCode() : "";
        String message = table.hasLastError() ? table.getLastError().getMessage() : "";
        return new org.devlive.pipeforge.engine.api.TableMetrics(
                table.getNodeId(),
                table.getTable(),
                table.getRows(),
                table.getRowsPerSecond(),
                table.getFailedBatches(),
                code.isEmpty() ? null : code,
                message.isEmpty() ? null : message,
                switch (table.getState()) {
                    case TABLE_STATE_RUNNING -> org.devlive.pipeforge.engine.api.TableMetrics.State.RUNNING;
                    case TABLE_STATE_FINISHED -> org.devlive.pipeforge.engine.api.TableMetrics.State.FINISHED;
                    case TABLE_STATE_FAILED -> org.devlive.pipeforge.engine.api.TableMetrics.State.FAILED;
                    case TABLE_STATE_SKIPPED -> org.devlive.pipeforge.engine.api.TableMetrics.State.SKIPPED;
                    default -> org.devlive.pipeforge.engine.api.TableMetrics.State.WAITING;
                });
    }

    public static TableSnapshot fromProto(org.devlive.pipeforge.engine.rpc.proto.TableMetrics table) {
        String code = table.hasLastError() ? table.getLastError().getCode() : "";
        String message = table.hasLastError() ? table.getLastError().getMessage() : "";
        return new TableSnapshot(
                table.getNodeId(),
                table.getTable(),
                table.getRows(),
                table.getFailedBatches(),
                code.isEmpty() ? null : code,
                message.isEmpty() ? null : message,
                table.getState() == org.devlive.pipeforge.engine.rpc.proto.TableState.TABLE_STATE_SKIPPED);
    }

    public static TaskMetricsSnapshot fromProto(TaskMetrics metrics) {
        List<OperatorSnapshot> operators = new ArrayList<>(metrics.getOperatorsCount());
        for (OperatorMetrics operator : metrics.getOperatorsList()) {
            operators.add(new OperatorSnapshot(
                    operator.getNodeId(),
                    operator.getRowsIn(),
                    operator.getRowsOut(),
                    operator.getRowsFiltered(),
                    operator.getRowsExpanded(),
                    operator.getSelfTimeNanos(),
                    operator.getRowsDirty(),
                    operator.getCountersMap()));
        }
        return new TaskMetricsSnapshot(
                operators,
                metrics.getRunningNanos(),
                metrics.getIdleNanos(),
                metrics.getReaderWaitNanos(),
                metrics.getWriterWaitNanos(),
                metrics.getBackPressuredNanos(),
                metrics.getBytesOut(),
                metrics.getBytesIn(),
                metrics.getQueueDepth(),
                metrics.getQueueCapacity(),
                metrics.getMemoryBytes(),
                metrics.getDirtySamplesList().stream()
                        .map(ProtoMapping::fromProto)
                        .toList(),
                metrics.getThrottleWaitNanos(),
                metrics.getOutputsList().stream()
                        .map(o -> new OutputSnapshot(
                                o.getOutputIndex(),
                                o.getLocalBytes(),
                                o.getRemoteBytes(),
                                o.getCreditWaitNanos(),
                                o.getQueuedBuffers()))
                        .toList(),
                metrics.getTablesList().stream().map(ProtoMapping::fromProto).toList());
    }

    public static org.devlive.pipeforge.engine.rpc.proto.DirtySample toProto(
            org.devlive.pipeforge.core.dirty.DirtySample sample) {
        var builder = org.devlive.pipeforge.engine.rpc.proto.DirtySample.newBuilder()
                .setNodeId(sample.node())
                .setCode(sample.code())
                .setMessage(sample.message())
                .setRow(sample.row())
                .setAtMs(sample.atMs());
        if (sample.table() != null) {
            builder.setTable(sample.table());
        }
        return builder.build();
    }

    public static org.devlive.pipeforge.core.dirty.DirtySample fromProto(
            org.devlive.pipeforge.engine.rpc.proto.DirtySample sample) {
        return new org.devlive.pipeforge.core.dirty.DirtySample(
                sample.getNodeId(),
                sample.getTable().isEmpty() ? null : sample.getTable(),
                sample.getCode(),
                sample.getMessage(),
                sample.getRow(),
                sample.getAtMs());
    }

    // ----------------------------------------------------------------------------- errors

    /** The error as a message: code, name, parameters as text, scope, kind, English text and causes. */
    public static ErrorInfo toProto(PipeForgeException error) {
        ErrorInfo.Builder builder = ErrorInfo.newBuilder()
                .setCode(error.code().id())
                .setName(error.code().name())
                .setMessage(error.localizedMessage("en-US"))
                .setKind(error.kind().name())
                .addAllCauses(PipeForgeException.causeChain(error));
        error.params().forEach((name, value) -> builder.putParams(name, String.valueOf(value)));
        error.scope().toMap().forEach((name, value) -> builder.putScope(name, String.valueOf(value)));
        return builder.build();
    }

    /**
     * The error of a message, with its causes as {@link RemoteCause}s. Parameters arrive as text, in
     * the order of their names.
     *
     * @throws IllegalArgumentException if the code or name is malformed
     */
    public static PipeForgeException fromProto(ErrorInfo error) {
        Map<String, String> params = new TreeMap<>(error.getParamsMap());
        ErrorCode code = ErrorCode.define(
                error.getCode(), error.getName(), params.keySet().toArray(String[]::new));
        PipeForgeException.Builder builder = PipeForgeException.of(code)
                .scope(ErrorScope.fromMap(error.getScopeMap()))
                .cause(RemoteCause.chain(error.getCausesList()));
        params.forEach(builder::param);
        if (!error.getKind().isEmpty()) {
            builder.kind(ErrorKind.valueOf(error.getKind()));
        }
        return builder.build();
    }

    // ----------------------------------------------------------------------------- events

    /** The payload of an operator event; the client adds header, target and sequence number. */
    public static org.devlive.pipeforge.engine.rpc.proto.OperatorEvent.Builder toProto(OperatorEvent event) {
        var builder = org.devlive.pipeforge.engine.rpc.proto.OperatorEvent.newBuilder()
                .setNodeId(event.node());
        return switch (event) {
            case OperatorEvent.AddSplits add -> {
                var splits = org.devlive.pipeforge.engine.rpc.proto.AddSplits.newBuilder();
                add.splits().forEach(split -> splits.addSplits(toProto(split)));
                yield builder.setAddSplits(splits);
            }
            case OperatorEvent.NoMoreSplits none -> builder.setNoMoreSplits(
                    org.devlive.pipeforge.engine.rpc.proto.NoMoreSplits.getDefaultInstance());
            case OperatorEvent.RateLimit limit -> builder.setRateLimit(
                    org.devlive.pipeforge.engine.rpc.proto.RateLimitQuota.newBuilder()
                            .setRowsPerSecond(limit.rowsPerSecond())
                            .setBytesPerSecond(limit.bytesPerSecond()));
        };
    }

    /**
     * The operator event of a message.
     *
     * @throws IllegalArgumentException for events this engine version does not handle yet
     */
    public static OperatorEvent fromProto(org.devlive.pipeforge.engine.rpc.proto.OperatorEvent event) {
        return switch (event.getEventCase()) {
            case ADD_SPLITS -> new OperatorEvent.AddSplits(
                    event.getNodeId(),
                    event.getAddSplits().getSplitsList().stream()
                            .map(ProtoMapping::fromProto)
                            .toList());
            case NO_MORE_SPLITS -> new OperatorEvent.NoMoreSplits(event.getNodeId());
            case RATE_LIMIT -> new OperatorEvent.RateLimit(
                    event.getNodeId(),
                    event.getRateLimit().getRowsPerSecond(),
                    event.getRateLimit().getBytesPerSecond());
            default -> throw new IllegalArgumentException(
                    "Operator event " + event.getEventCase() + " is not handled by this engine version");
        };
    }

    /**
     * The payload of a reader message; the client adds header and sequence number.
     *
     * @throws IllegalArgumentException for custom reader events: they are plugin objects, and the
     *     protocol carries them only once sources declare a serializer for them
     */
    public static org.devlive.pipeforge.engine.rpc.proto.ReaderEvent.Builder toProto(ReaderMessage message) {
        var builder = org.devlive.pipeforge.engine.rpc.proto.ReaderEvent.newBuilder()
                .setSource(toProto(message.task()))
                .setNodeId(message.node());
        return switch (message) {
            case ReaderMessage.SplitRequest request -> builder.setSplitRequest(
                    org.devlive.pipeforge.engine.rpc.proto.SplitRequest.getDefaultInstance());
            case ReaderMessage.SplitsFinished finished -> builder.setSplitsFinished(
                    org.devlive.pipeforge.engine.rpc.proto.SplitsFinished.newBuilder()
                            .addAllSplitIds(finished.splitIds()));
            case ReaderMessage.Custom custom -> throw new IllegalArgumentException("Custom reader events of node '"
                    + custom.node() + "' cannot be sent to another process yet; they need a serializer of the source");
        };
    }

    /**
     * The reader message of an event.
     *
     * @throws IllegalArgumentException for custom events, see {@link #toProto(ReaderMessage)}
     */
    public static ReaderMessage fromProto(org.devlive.pipeforge.engine.rpc.proto.ReaderEvent event) {
        if (event.getEventCase() == org.devlive.pipeforge.engine.rpc.proto.ReaderEvent.EventCase.SPLIT_REQUEST) {
            return new ReaderMessage.SplitRequest(fromProto(event.getSource()), event.getNodeId());
        }
        if (event.getEventCase() == org.devlive.pipeforge.engine.rpc.proto.ReaderEvent.EventCase.SPLITS_FINISHED) {
            return new ReaderMessage.SplitsFinished(
                    fromProto(event.getSource()),
                    event.getNodeId(),
                    event.getSplitsFinished().getSplitIdsList());
        }
        throw new IllegalArgumentException(
                "Reader event " + event.getEventCase() + " is not handled by this engine version");
    }

    // ----------------------------------------------------------------------------- task state

    /** The update without its header. */
    public static org.devlive.pipeforge.engine.rpc.proto.TaskStateUpdate.Builder toProto(TaskStateUpdate update) {
        var builder = org.devlive.pipeforge.engine.rpc.proto.TaskStateUpdate.newBuilder()
                .setId(toProto(update.id()))
                .setState(toProto(update.state()));
        if (update.error() != null) {
            builder.setError(toProto(update.error()));
        }
        update.committables().forEach(c -> builder.addCommittables(toProto(c)));
        if (update.metrics() != null) {
            builder.setFinalMetrics(toProto(update.metrics()));
        }
        return builder;
    }

    public static TaskStateUpdate fromProto(org.devlive.pipeforge.engine.rpc.proto.TaskStateUpdate update) {
        return new TaskStateUpdate(
                fromProto(update.getId()),
                fromProto(update.getState()),
                update.hasError() ? fromProto(update.getError()) : null,
                update.getCommittablesList().stream()
                        .map(ProtoMapping::fromProto)
                        .toList(),
                update.hasFinalMetrics() ? fromProto(update.getFinalMetrics()) : null);
    }

    /** The inputs of a deployment in their Protobuf form. */
    public static java.util.List<org.devlive.pipeforge.engine.rpc.proto.InputGateDescriptor> toProtoInputs(
            java.util.List<TaskDeployment.Input> inputs) {
        java.util.List<org.devlive.pipeforge.engine.rpc.proto.InputGateDescriptor> gates = new java.util.ArrayList<>();
        for (TaskDeployment.Input input : inputs) {
            var gate = org.devlive.pipeforge.engine.rpc.proto.InputGateDescriptor.newBuilder()
                    .setInputIndex(input.index())
                    .setUpstreamVertex(input.upstreamVertex());
            for (TaskDeployment.Channel channel : input.channels()) {
                String address = channel.producerAddress();
                gate.addChannels(org.devlive.pipeforge.engine.rpc.proto.InputChannelDescriptor.newBuilder()
                        .setPartition(org.devlive.pipeforge.engine.rpc.proto.ResultPartitionId.newBuilder()
                                .setProducer(toProto(channel.producer()))
                                .setOutputIndex(channel.outputIndex()))
                        .setSubpartition(channel.subpartition())
                        .setProducerDataAddress(address == null ? "" : address)
                        .setLocal(address == null));
            }
            gates.add(gate.build());
        }
        return gates;
    }

    /** The inputs of a deployment from their Protobuf form. */
    public static java.util.List<TaskDeployment.Input> fromProtoInputs(
            java.util.List<org.devlive.pipeforge.engine.rpc.proto.InputGateDescriptor> gates) {
        java.util.List<TaskDeployment.Input> inputs = new java.util.ArrayList<>();
        for (var gate : gates) {
            java.util.List<TaskDeployment.Channel> channels = new java.util.ArrayList<>();
            for (var channel : gate.getChannelsList()) {
                channels.add(new TaskDeployment.Channel(
                        fromProto(channel.getPartition().getProducer()),
                        channel.getPartition().getOutputIndex(),
                        channel.getSubpartition(),
                        channel.getLocal() || channel.getProducerDataAddress().isEmpty()
                                ? null
                                : channel.getProducerDataAddress()));
            }
            inputs.add(new TaskDeployment.Input(gate.getInputIndex(), gate.getUpstreamVertex(), channels));
        }
        return inputs;
    }

    /** The outputs of a chain as the result partitions of its deployment. */
    public static java.util.List<org.devlive.pipeforge.engine.rpc.proto.ResultPartitionDescriptor> outputs(
            java.util.List<ChainDescriptor.Output> outputs) {
        return outputs.stream()
                .map(o -> org.devlive.pipeforge.engine.rpc.proto.ResultPartitionDescriptor.newBuilder()
                        .setOutputIndex(o.index())
                        .setSubpartitions(o.subpartitions())
                        .setPartitioning(ChainCodec.partitioning(o.partitioning()))
                        .build())
                .toList();
    }
}
