package com.seatforge.booking.grpc;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import org.slf4j.MDC;

/** Forwards the current request's id to the called service as the x-request-id header. */
public class RequestIdClientInterceptor implements ClientInterceptor {

    public static final String MDC_KEY = "requestId";

    static final Metadata.Key<String> HEADER =
            Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER);

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
            MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        String requestId = MDC.get(MDC_KEY);   // read on the calling thread
        return new ForwardingClientCall.SimpleForwardingClientCall<>(next.newCall(method, callOptions)) {
            @Override
            public void start(Listener<RespT> responseListener, Metadata headers) {
                if (requestId != null) {
                    headers.put(HEADER, requestId);
                }
                super.start(responseListener, headers);
            }
        };
    }
}