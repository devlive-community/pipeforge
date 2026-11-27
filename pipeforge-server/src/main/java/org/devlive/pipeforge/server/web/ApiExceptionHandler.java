/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.web;

import jakarta.servlet.http.HttpServletRequest;
import org.devlive.pipeforge.common.error.ErrorCategory;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorInfo;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Turns every failure into the structured error object, localized by {@code Accept-Language}.
 *
 * <table>
 *   <caption>HTTP status by error</caption>
 *   <tr><td>{@code PF-CONF-0007} REQUEST_INVALID</td><td>400 (404, 405, 415 for unknown paths, methods, media types)</td></tr>
 *   <tr><td>{@code PF-PLUG-0001} PLUGIN_NOT_FOUND, {@code PF-CONF-0010} RUN_NOT_FOUND, {@code PF-CLUS-0012}
 *   TASK_LOG_NOT_FOUND, {@code PF-CLUS-0020} WORKER_NOT_FOUND</td><td>404</td></tr>
 *   <tr><td>{@code PF-CLUS-0019} FAILOVER_UNAVAILABLE</td><td>409</td></tr>
 *   <tr><td>{@code PF-CLUS-0015} MASTER_NOT_CONFIGURED, {@code PF-CLUS-0008} RPC_UNAVAILABLE, {@code PF-CLUS-0018}
 *   NOT_LEADER</td><td>503</td></tr>
 *   <tr><td>other CONF, PLAN, PLUG and DATA errors</td><td>422</td></tr>
 *   <tr><td>everything else</td><td>500</td></tr>
 * </table>
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /** How often an error the cluster is in, not one of the request, is logged at most: once a minute. */
    static final java.time.Duration QUIET = java.time.Duration.ofMinutes(1);

    /** When each such error was last logged, by its code, in {@link System#nanoTime}. */
    private final java.util.Map<ErrorCode, Long> logged = new java.util.concurrent.ConcurrentHashMap<>();

    private final java.util.function.LongSupplier nanos;

    public ApiExceptionHandler() {
        this(System::nanoTime);
    }

    ApiExceptionHandler(java.util.function.LongSupplier nanos) {
        this.nanos = nanos;
    }

    @ExceptionHandler(PipeForgeException.class)
    public ResponseEntity<ErrorInfo> pipeforge(PipeForgeException e, HttpServletRequest http) {
        HttpStatus status = status(e);
        if (status == HttpStatus.SERVICE_UNAVAILABLE) {
            // the state of the cluster, asked about every few seconds while a page is open: no
            // stack trace, and once a minute; a server without a master says so once
            if (due(e.code())) {
                LOG.warn("{} {} (logged at most once a minute)", e.code().id(), e.getMessage());
            }
        } else if (status.is5xxServerError()) {
            LOG.error("Request failed", e);
        }
        return ResponseEntity.status(status)
                .body(e.toErrorInfo(Languages.of(http.getHeader(HttpHeaders.ACCEPT_LANGUAGE))));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorInfo> unreadable(HttpMessageNotReadableException e, HttpServletRequest http) {
        return request(HttpStatus.BAD_REQUEST, "the body is missing or is not valid JSON for this endpoint", http);
    }

    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ErrorInfo> parameter(Exception e, HttpServletRequest http) {
        return request(HttpStatus.BAD_REQUEST, String.valueOf(e.getMessage()), http);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorInfo> notFound(NoResourceFoundException e, HttpServletRequest http) {
        return request(HttpStatus.NOT_FOUND, "there is no endpoint /" + e.getResourcePath(), http);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorInfo> method(HttpRequestMethodNotSupportedException e, HttpServletRequest http) {
        return request(HttpStatus.METHOD_NOT_ALLOWED, "the endpoint does not support " + e.getMethod(), http);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ErrorInfo> mediaType(HttpMediaTypeNotSupportedException e, HttpServletRequest http) {
        return request(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "send the body as application/json", http);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorInfo> unexpected(Exception e, HttpServletRequest http) {
        return pipeforge(PipeForgeException.wrap(e), http);
    }

    /** Whether an error of {@code code} is to be logged now: the first time, then after {@link #QUIET}. */
    boolean due(ErrorCode code) {
        long now = nanos.getAsLong();
        boolean[] due = {false};
        logged.compute(code, (key, last) -> {
            if (last == null || now - last >= QUIET.toNanos()) {
                due[0] = true;
                return now;
            }
            return last;
        });
        return due[0];
    }

    static HttpStatus status(PipeForgeException e) {
        ErrorCode code = e.code();
        if (code.equals(ErrorCode.REQUEST_INVALID)) {
            return HttpStatus.BAD_REQUEST;
        }
        if (code.equals(ErrorCode.PLUGIN_NOT_FOUND)
                || code.equals(ErrorCode.RUN_NOT_FOUND)
                || code.equals(ErrorCode.TASK_LOG_NOT_FOUND)
                || code.equals(ErrorCode.WORKER_NOT_FOUND)) {
            return HttpStatus.NOT_FOUND;
        }
        if (code.equals(ErrorCode.MASTER_NOT_CONFIGURED)
                || code.equals(ErrorCode.RPC_UNAVAILABLE)
                || code.equals(ErrorCode.NOT_LEADER)) {
            return HttpStatus.SERVICE_UNAVAILABLE;
        }
        if (code.equals(ErrorCode.FAILOVER_UNAVAILABLE)) {
            return HttpStatus.CONFLICT;
        }
        ErrorCategory category = code.category();
        return switch (category) {
            case CONF, PLAN, PLUG, DATA -> HttpStatus.UNPROCESSABLE_CONTENT;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }

    private static ResponseEntity<ErrorInfo> request(HttpStatus status, String reason, HttpServletRequest http) {
        PipeForgeException error = PipeForgeException.of(ErrorCode.REQUEST_INVALID)
                .param("reason", reason)
                .build();
        return ResponseEntity.status(status)
                .body(error.toErrorInfo(Languages.of(http.getHeader(HttpHeaders.ACCEPT_LANGUAGE))));
    }
}
