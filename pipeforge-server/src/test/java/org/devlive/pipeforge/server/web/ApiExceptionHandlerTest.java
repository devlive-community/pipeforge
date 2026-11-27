/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ApiExceptionHandlerTest {

    @Test
    void theStateOfTheClusterIsLoggedOnceAMinutePerError() {
        AtomicLong clock = new AtomicLong(1_000);
        ApiExceptionHandler handler = new ApiExceptionHandler(clock::get);
        assertThat(handler.due(ErrorCode.MASTER_NOT_CONFIGURED)).isTrue();
        assertThat(handler.due(ErrorCode.MASTER_NOT_CONFIGURED)).isFalse();
        // another error is logged on its own
        assertThat(handler.due(ErrorCode.RPC_UNAVAILABLE)).isTrue();
        clock.addAndGet(ApiExceptionHandler.QUIET.toNanos() - 1);
        assertThat(handler.due(ErrorCode.MASTER_NOT_CONFIGURED)).isFalse();
        clock.addAndGet(1);
        assertThat(handler.due(ErrorCode.MASTER_NOT_CONFIGURED)).isTrue();
        assertThat(handler.due(ErrorCode.MASTER_NOT_CONFIGURED)).isFalse();
    }

    @Test
    void aServerWithoutAMasterIsUnavailableNotBroken() {
        PipeForgeException none =
                PipeForgeException.of(ErrorCode.MASTER_NOT_CONFIGURED).build();
        assertThat(ApiExceptionHandler.status(none)).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        var answer =
                new ApiExceptionHandler().pipeforge(none, new org.springframework.mock.web.MockHttpServletRequest());
        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(answer.getBody()).isNotNull();
        assertThat(answer.getBody().code()).isEqualTo("PF-CLUS-0015");
    }
}
