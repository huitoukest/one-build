package com.onebuild.verify;

/** 单次 HTTP 探测结果（不循环、不含延迟）。 */
public record ProbeAttempt(
        boolean hasResponse,
        int statusCode,
        String body,
        String excerpt,
        long elapsedMs,
        String error,
        boolean timedOut,
        boolean cancelled) {
}
