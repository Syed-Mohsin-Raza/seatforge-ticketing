package com.seatforge.booking.grpc;

import io.grpc.ClientInterceptor;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;

/** Builds the standard interceptor chain for an outgoing gRPC channel. */
final class GrpcClientSupport {

    private GrpcClientSupport() {
    }

    static List<ClientInterceptor> interceptorsFor(String target,
                                                   MeterRegistry registry,
                                                   ObjectProvider<Tracer> tracer,
                                                   ObjectProvider<Propagator> propagator) {
        List<ClientInterceptor> interceptors = new ArrayList<>();
        Tracer availableTracer = tracer.getIfAvailable();
        Propagator availablePropagator = propagator.getIfAvailable();
        if (availableTracer != null && availablePropagator != null) {
            interceptors.add(new TracingClientInterceptor(availableTracer, availablePropagator, target));
        }
        interceptors.add(new RequestIdClientInterceptor());
        interceptors.add(new GrpcClientMetricsInterceptor(registry, target));
        return interceptors;
    }
}