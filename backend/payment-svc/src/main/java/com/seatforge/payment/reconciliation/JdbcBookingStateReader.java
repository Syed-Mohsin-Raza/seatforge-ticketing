package com.seatforge.payment.reconciliation;

import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/**
 * Reads booking state straight from booking-api's table. This is a deliberate, read-only
 * coupling to the shared database (ADR-0001); it is hidden behind BookingStateReader so it
 * can be replaced by a service call later.
 */
@Component
public class JdbcBookingStateReader implements BookingStateReader {

    private static final String SQL = """
            SELECT status,
                   payment_authorization_id,
                   (hold_expires_at IS NOT NULL AND hold_expires_at <= clock_timestamp()) AS hold_expired
              FROM public.bookings
             WHERE id = ?
            """;

    private final DataSource dataSource;

    public JdbcBookingStateReader(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public Optional<BookingSnapshot> find(long bookingId) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SQL)) {
            statement.setLong(1, bookingId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new BookingSnapshot(
                        rs.getString(1), rs.getString(2), rs.getBoolean(3)));
            }
        } catch (SQLException e) {
            // A failed read is NOT "booking missing": surface it so nothing is acted on.
            throw new IllegalStateException("Could not read booking " + bookingId, e);
        }
    }
}