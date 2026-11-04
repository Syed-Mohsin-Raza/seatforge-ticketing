package com.seatforge.booking.web;

import com.seatforge.booking.TestcontainersConfiguration;
import com.seatforge.booking.domain.Event;
import com.seatforge.booking.domain.Seat;
import com.seatforge.booking.repository.EventRepository;
import com.seatforge.booking.repository.SeatRepository;
import com.seatforge.booking.web.dto.AuthResponse;
import com.seatforge.booking.web.dto.BookingResponse;
import com.seatforge.booking.web.dto.HoldSeatRequest;
import com.seatforge.booking.web.dto.RegisterRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@Import(TestcontainersConfiguration.class)
class BookingControllerIntegrationTest {

    @Autowired TestRestTemplate restTemplate;
    @Autowired EventRepository eventRepository;
    @Autowired SeatRepository seatRepository;

    private Long seatId;
    private String authToken;


    @BeforeEach
    void setUp() {
        Event event = Event.create("Test Concert", "Test Arena", Instant.now().plus(Duration.ofDays(30)));
        event = eventRepository.save(event);
        Seat seat = Seat.create(event, "A", "1", 1, 5000);
        seat = seatRepository.save(seat);
        seatId = seat.getId();

        // NEW: register a user and capture the token
        var reg = restTemplate.postForEntity(
                "/api/v1/auth/register",
                new RegisterRequest("test-" + System.nanoTime() + "@example.com", "password123"),
                AuthResponse.class);
        var regBody = reg.getBody();
        assertThat(regBody).as("register response body").isNotNull();
        authToken = regBody.token();
    }

    // NEW: helper for authenticated requests
    private <T> org.springframework.http.ResponseEntity<T> postAuthed(String path, Object body, Class<T> type) {
        var headers = new org.springframework.http.HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        return restTemplate.exchange(
                path,
                org.springframework.http.HttpMethod.POST,
                new org.springframework.http.HttpEntity<>(body, headers),
                type);
    }

    @Disabled("Requires hold-svc on :9090 backed by the same DB; end-to-end verified manually; pending ADR-0005 follow-up")
    @Test
    void holdConfirmCancelLifecycle() {
        // Hold
        ResponseEntity<BookingResponse> holdResp = restTemplate.postForEntity(
                "/api/v1/bookings/holds",
                new HoldSeatRequest(seatId),
                BookingResponse.class);
        assertThat(holdResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(holdResp.getBody()).isNotNull();
        assertThat(holdResp.getBody().status()).isEqualTo("HELD");
        Long bookingId = holdResp.getBody().id();

        // Confirm
        ResponseEntity<BookingResponse> confirmResp = restTemplate.postForEntity(
                "/api/v1/bookings/" + bookingId + "/confirm", null, BookingResponse.class);
        assertThat(confirmResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(confirmResp.getBody().status()).isEqualTo("CONFIRMED");

        // Second hold attempt should fail (seat is CONFIRMED)
        ResponseEntity<String> secondHold = restTemplate.postForEntity(
                "/api/v1/bookings/holds",
                new HoldSeatRequest(seatId),
                String.class);
        assertThat(secondHold.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // Cancel
        restTemplate.delete("/api/v1/bookings/" + bookingId);

        // Verify: seat is now holdable again (cancellation freed it)
        ResponseEntity<BookingResponse> rehold = restTemplate.postForEntity(
                "/api/v1/bookings/holds",
                new HoldSeatRequest(seatId),
                BookingResponse.class);
        assertThat(rehold.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(rehold.getBody()).isNotNull();
        assertThat(rehold.getBody().status()).isEqualTo("HELD");

    }

    @Test
    void holdWithInvalidRequestReturns400() {
        var resp = postAuthed("/api/v1/bookings/holds", new HoldSeatRequest(null), String.class);
        assertThat(resp).isNotNull();
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}