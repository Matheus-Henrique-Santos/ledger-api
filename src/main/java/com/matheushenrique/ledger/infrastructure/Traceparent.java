package com.matheushenrique.ledger.infrastructure;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import java.util.regex.Pattern;

/** Header traceparent do W3C Trace Context (versão 00) a partir do span corrente. */
final class Traceparent {

    private static final Pattern VALID = Pattern.compile("00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}");

    private Traceparent() {}

    /** traceparent do span corrente, ou null fora de um rastreio (job agendado, tracing desligado). */
    static String current(Tracer tracer) {
        Span span = tracer == null ? null : tracer.currentSpan();
        return span == null ? null : of(span.context());
    }

    static String of(TraceContext context) {
        String value = "00-" + context.traceId() + "-" + context.spanId() + "-"
            + (Boolean.TRUE.equals(context.sampled()) ? "01" : "00");
        return isValid(value) ? value : null;
    }

    static boolean isValid(String value) {
        return value != null && VALID.matcher(value).matches();
    }
}
