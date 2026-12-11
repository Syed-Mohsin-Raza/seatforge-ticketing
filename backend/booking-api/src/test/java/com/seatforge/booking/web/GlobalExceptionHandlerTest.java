package com.seatforge.booking.web;

import com.seatforge.booking.domain.Booking;
import com.seatforge.booking.service.exceptions.DependencyUnavailableException;
import com.seatforge.booking.service.exceptions.PaymentRequiredException;
import org.junit.jupiter.api.Test;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GlobalExceptionHandlerTest {

    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new ThrowingController())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @Test
    void dependencyUnavailable_is503() throws Exception {
        mvc.perform(get("/test/unavailable")).andExpect(status().isServiceUnavailable());
    }

    @Test
    void concurrentModification_is409() throws Exception {
        mvc.perform(get("/test/concurrent")).andExpect(status().isConflict());
    }

    @Test
    void paymentDeclined_is402() throws Exception {
        mvc.perform(get("/test/declined")).andExpect(status().isPaymentRequired());
    }

    @RestController
    static class ThrowingController {

        @GetMapping("/test/unavailable")
        String unavailable() {
            throw new DependencyUnavailableException("down", new RuntimeException("cause"));
        }

        @GetMapping("/test/concurrent")
        String concurrent() {
            throw new ObjectOptimisticLockingFailureException(Booking.class, 1L);
        }

        @GetMapping("/test/declined")
        String declined() {
            throw new PaymentRequiredException("declined");
        }
    }
}