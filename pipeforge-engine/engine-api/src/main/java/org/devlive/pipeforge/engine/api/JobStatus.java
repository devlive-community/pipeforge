/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.api;

/**
 * The status of a job in the engine. The names follow the run state machine of the control plane;
 * states that only the control plane knows, such as {@code QUEUE} or {@code RETRY_WAIT}, are not
 * reported by engines.
 */
public enum JobStatus {
    /** Accepted; tasks are being deployed. */
    CREATED,
    /** Tasks are running. */
    RUNNING,
    /** A cancel was requested; tasks are stopping. */
    CANCELLING,
    /** Every source ended and every sink wrote and committed its data. */
    SUCCESS,
    /** A task or the job master failed; the result carries the error. */
    FAILED,
    /** Stopped on request. */
    CANCELLED,
    /** Taking the savepoint it pauses with; its sources read no more. */
    PAUSING,
    /** Stopped with a savepoint, its slots given back; a new attempt goes on from the savepoint. */
    PAUSED,
    /** Its tasks ended; its sinks take back what it wrote before it ends failed or cancelled. */
    ROLLING_BACK;

    /** Whether the job master is done with the run; a paused run may go on in a new attempt. */
    public boolean isTerminal() {
        return this == SUCCESS || this == FAILED || this == CANCELLED || this == PAUSED;
    }
}
