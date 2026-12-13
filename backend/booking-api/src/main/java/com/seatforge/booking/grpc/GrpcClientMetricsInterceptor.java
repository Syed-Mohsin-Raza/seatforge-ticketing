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
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/** Times every outgoing gRPC call, tagged by target service, method and final status code. */
public class GrpcClientMetricsInterceptor implements ClientInterceptor {

    private final MeterRegistry registry;
    private final String target;

    public GrpcClientMetricsInterceptor(MeterRegistry registry, String target) {
        this.registry = registry;
        this.target = target;
    }

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
            MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        Timer.Sample sample = Timer.start(registry);
        return new ForwardingClientCall.SimpleForwardingClientCall<>(next.newCall(method, callOptions)) {
            @Override
            public void start(Listener<RespT> responseListener, Metadata headers) {
                super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(responseListener) {
                    @Override
                    public void onClose(Status status, Metadata trailers) {
                        sample.stop(Timer.builder("seatforge.grpc.client.duration")
                                .tag("target", target)
                                .tag("method", String.valueOf(method.getBareMethodName()))
                                .tag("code", status.getCode().name())
                                .publishPercentileHistogram()
                                .register(registry));
                        super.onClose(status, trailers);
                    }
                }, headers);
            }
        };
    }
}