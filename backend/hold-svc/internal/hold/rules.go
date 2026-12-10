package hold

import "errors"

// ErrInvalidRequest marks a request rejected before it touches the database.
var ErrInvalidRequest = errors.New("invalid request")

const (
	// MaxHoldSeconds caps how long one hold may block a seat (15 minutes).
	MaxHoldSeconds = 900
	// MaxUserIDLength matches bookings.user_id VARCHAR(64).
	MaxUserIDLength = 64
)
