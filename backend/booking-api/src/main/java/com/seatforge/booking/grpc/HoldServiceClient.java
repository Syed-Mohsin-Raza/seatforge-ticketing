package com.seatforge.booking.grpc;

import com.seatforge.hold.v1.HoldServiceGrpc;
import com.seatforge.hold.v1.ReserveSeatRequest;
import com.seatforge.hold.v1.ReserveSeatResponse;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

@Component
public class HoldServiceClient {

    private final ManagedChannel channel;
    private final HoldServiceGrpc.HoldServiceBlockingStub stub;

    public HoldServiceClient(
            @Value("${seatforge.hold-svc.address:localhost:9090}") String address,
            MeterRegistry registry,
            ObjectProvider<Tracer> tracer,
            ObjectProvider<Propagator> propagator) {
        String hostPort = address.replace("static://", "").replace("dns:///", "");
        String[] parts = hostPort.split(":");
        String host = parts[0];
        int port = parts.length > 1 ? Integer.parseInt(parts[1]) : 9090;

        this.channel = ManagedChannelBuilder.forAddress(host, port)
                .usePlaintext()
                .intercept(GrpcClientSupport.interceptorsFor("hold-svc", registry, tracer, propagator))
                .build();
        this.stub = HoldServiceGrpc.newBlockingStub(channel);
    }

    public ReserveSeatResponse reserveSeat(long seatId, String userId, Duration duration) {
        return stub.withDeadlineAfter(5, TimeUnit.SECONDS)
                .reserveSeat(ReserveSeatRequest.newBuilder()
                        .setSeatId(seatId)
                        .setUserId(userId)
                        .setHoldDurationSeconds((int) duration.toSeconds())
                        .build());
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        channel.shutdown().awaitTermination(5, TimeUnit.SECONDS);
    }
}