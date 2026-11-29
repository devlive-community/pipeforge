/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.plan;

/**
 * What planning does with a column whose types in the inputs of a node do not merge
 * ({@code env.schema.merge-conflict}, unified schema design, section 5).
 */
public enum MergeConflict {
    /** Planning fails with {@code PF-PLAN-0002}, naming the table, the column and the inputs. */
    FAIL,
    /**
     * The column becomes a {@code STRING}, with a warning. {@code TIMESTAMP} with {@code
     * TIMESTAMP_LTZ} still fails: their meaning differs, so one of them is converted explicitly.
     */
    TO_STRING
}
