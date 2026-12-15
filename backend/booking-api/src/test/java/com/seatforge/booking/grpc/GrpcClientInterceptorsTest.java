package com.seatforge.booking.grpc;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import static org.assertj.core.api.Assertions.assertThat;

class GrpcClientInterceptorsTest {

    private static final MethodDescriptor.Marshaller<String> STRINGS = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(String value) {
            return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String parse(InputStream stream) {
            try {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    };

    private static final MethodDescriptor<String, String> METHOD = MethodDescriptor.<String, String>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName(MethodDescriptor.generateFullMethodName("seatforge.hold.v1.HoldService", "ReserveSeat"))
            .setRequestMarshaller(STRINGS)
            .setResponseMarshaller(STRINGS)
            .build();

    private static final class FakeCall extends ClientCall<String, String> {
        Listener<String> listener;
        Metadata headers;

        @Override
        public void start(Listener<String> responseListener, Metadata headers) {
            this.listener = responseListener;
            this.headers = headers;
        }

        @Override
        public void request(int numMessages) {
        }

        @Override
        public void cancel(String message, Throwable cause) {
        }

        @Override
        public void halfClose() {
        }

        @Override
        public void sendMessage(String message) {
        }
    }

    private static Channel channelReturning(FakeCall call) {
        return new Channel() {
            @Override
            @SuppressWarnings("unchecked")
            public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(MethodDescriptor<ReqT, RespT> method, CallOptions options) {
                return (ClientCall<ReqT, RespT>) call;
            }

            @Override
            public String authority() {
                return "test";
            }
        };
    }

    @Test
    void metricsInterceptor_recordsTheCallWithItsFinalStatusCode() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FakeCall fake = new FakeCall();
        ClientCall<String, String> call = new GrpcClientMetricsInterceptor(registry, "hold-svc")
                .interceptCall(METHOD, CallOptions.DEFAULT, channelReturning(fake));

        call.start(new ClientCall.Listener<String>() {
        }, new Metadata());
        fake.listener.onClose(Status.UNAVAILABLE, new Metadata());

        Timer timer = registry.get("seatforge.grpc.client.duration")
                .tag("target", "hold-svc")
                .tag("method", "ReserveSeat")
                .tag("code", "UNAVAILABLE")
                .timer();
        assertThat(timer.count()).isEqualTo(1);
    }

    @Test
    void requestIdInterceptor_forwardsTheCurrentRequestId() {
        FakeCall fake = new FakeCall();
        MDC.put(RequestIdClientInterceptor.MDC_KEY, "req-42");
        try {
            ClientCall<String, String> call = new RequestIdClientInterceptor()
                    .interceptCall(METHOD, CallOptions.DEFAULT, channelReturning(fake));
            call.start(new ClientCall.Listener<String>() {
            }, new Metadata());
        } finally {
            MDC.remove(RequestIdClientInterceptor.MDC_KEY);
        }

        assertThat(fake.headers.get(RequestIdClientInterceptor.HEADER)).isEqualTo("req-42");
    }

    @Test
    void requestIdInterceptor_addsNothingWithoutARequestId() {
        FakeCall fake = new FakeCall();
        MDC.remove(RequestIdClientInterceptor.MDC_KEY);

        ClientCall<String, String> call = new RequestIdClientInterceptor()
                .interceptCall(METHOD, CallOptions.DEFAULT, channelReturning(fake));
        call.start(new ClientCall.Listener<String>() {
        }, new Metadata());

        assertThat(fake.headers.get(RequestIdClientInterceptor.HEADER)).isNull();
    }

    @Test
    void tracingInterceptor_injectsTheTraceContextAndEndsTheSpan() {
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class, RETURNS_SELF);
        when(tracer.nextSpan()).thenReturn(span);
        Propagator propagator = mock(Propagator.class);
        doAnswer(invocation -> {
            Propagator.Setter<Object> setter = invocation.getArgument(2);
            setter.set(invocation.getArgument(1), "traceparent",
                    "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
            return null;
        }).when(propagator).inject(any(), any(), any());

        FakeCall fake = new FakeCall();
        ClientCall<String, String> call = new TracingClientInterceptor(tracer, propagator, "hold-svc")
                .interceptCall(METHOD, CallOptions.DEFAULT, channelReturning(fake));
        call.start(new ClientCall.Listener<String>() {
        }, new Metadata());
        fake.listener.onClose(Status.OK, new Metadata());

        assertThat(fake.headers.get(Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER)))
                .startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736");
        verify(span).tag("rpc.grpc.status_code", "OK");
        verify(span).end();
        verify(span, never()).error(any(Throwable.class));
    }

    @Test
    void tracingInterceptor_marksTheSpanAsFailedWhenTheCallFails() {
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class, RETURNS_SELF);
        when(tracer.nextSpan()).thenReturn(span);

        FakeCall fake = new FakeCall();
        ClientCall<String, String> call = new TracingClientInterceptor(tracer, mock(Propagator.class), "hold-svc")
                .interceptCall(METHOD, CallOptions.DEFAULT, channelReturning(fake));
        call.start(new ClientCall.Listener<String>() {
        }, new Metadata());
        fake.listener.onClose(Status.UNAVAILABLE, new Metadata());

        verify(span).tag("rpc.grpc.status_code", "UNAVAILABLE");
        verify(span).error(any(Throwable.class));
        verify(span).end();
    }
}