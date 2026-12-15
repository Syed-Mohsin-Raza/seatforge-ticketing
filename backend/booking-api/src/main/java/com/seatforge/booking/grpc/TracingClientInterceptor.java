package com.seatforge.booking.grpc;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

/**
 * Opens a client span for every outgoing gRPC call (child of the current request's span),
 * propagates the W3C trace context to the callee and records the final status.
 */
public class TracingClientInterceptor implements ClientInterceptor {

    private final Tracer tracer;
    private final Propagator propagator;
    private final String target;

    public TracingClientInterceptor(Tracer tracer, Propagator propagator, String target) {
        this.tracer = tracer;
        this.propagator = propagator;
        this.target = target;
    }

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
            MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        Span span = tracer.nextSpan()
                .name("grpc " + target + "/" + method.getBareMethodName())
                .tag("rpc.system", "grpc")
                .tag("rpc.service", String.valueOf(method.getServiceName()))
                .tag("rpc.method", String.valueOf(method.getBareMethodName()))
                .start();

        ClientCall<ReqT, RespT> call;
        try {
            call = next.newCall(method, callOptions);
        } catch (RuntimeException e) {
            span.error(e);
            span.end();
            throw e;
        }

        return new ForwardingClientCall.SimpleForwardingClientCall<>(call) {
            @Override
            public void start(Listener<RespT> responseListener, Metadata headers) {
                propagator.inject(span.context(), headers, (carrier, key, value) ->
                        carrier.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value));

                super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(responseListener) {
                    @Override
                    public void onClose(Status status, Metadata trailers) {
                        span.tag("rpc.grpc.status_code", status.getCode().name());
                        if (!status.isOk()) {
                            span.error(status.getCause() != null
                                    ? status.getCause()
                                    : new StatusRuntimeException(status));
                        }
                        span.end();
                        super.onClose(status, trailers);
                    }
                }, headers);
            }
        };
    }
}