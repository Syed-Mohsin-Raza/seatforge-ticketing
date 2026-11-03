export interface AuthResponse {
  token: string;
  expiresAt: string;
  userId: string;
  email: string;
}

export interface EventSummary {
  id: number;
  name: string;
  venue: string;
  startsAt: string;
}

export interface SeatResponse {
  id: number;
  eventId: number;
  section: string;
  rowLabel: string;
  seatNumber: number;
  priceCents: number;
  status: "AVAILABLE" | "HELD" | "CONFIRMED";
}

export interface BookingResponse {
  id: number;
  seatId: number;
  eventId: number;
  userId: string;
  status: "HELD" | "CONFIRMED" | "CANCELLED" | "EXPIRED";
  holdExpiresAt: string | null;
  paymentAuthorizationId: string | null;
  createdAt: string;
}