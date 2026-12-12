import type {
  AuthResponse,
  BookingResponse,
  EventSummary,
  SeatResponse,
} from "./types";

const BASE_URL = process.env.NEXT_PUBLIC_API_URL ?? "http://localhost:8080";

export class ApiError extends Error {
  constructor(
    public status: number,
    public code: string,
    message: string,
  ) {
    super(message);
    this.name = "ApiError";
  }
}

type ErrorBody = { error?: string; message?: string };

async function request<T>(
  path: string,
  init: RequestInit = {},
  token?: string,
): Promise<T> {
  const headers: Record<string, string> = {
    "Content-Type": "application/json",
    ...((init.headers as Record<string, string>) ?? {}),
  };
  if (token) {
    headers["Authorization"] = `Bearer ${token}`;
  }

  const res = await fetch(`${BASE_URL}${path}`, { ...init, headers });

  if (res.status === 204) {
    return undefined as T;
  }

  const text = await res.text();
  let body: unknown = null;
  if (text) {
    try {
      body = JSON.parse(text);
    } catch {
      if (res.ok) {
        throw new ApiError(res.status, "BAD_RESPONSE", "The server returned an unreadable response.");
      }
      // Non-JSON error bodies (for example a proxy's HTML page) fall through to the generic message.
    }
  }

  if (!res.ok) {
    const errorBody = (body ?? {}) as ErrorBody;
    const code = errorBody.error ?? `HTTP_${res.status}`;
    const message = errorBody.message ?? `Request failed with status ${res.status}`;
    throw new ApiError(res.status, code, message);
  }

  return body as T;
}

export const api = {
  register: (email: string, password: string): Promise<AuthResponse> =>
    request<AuthResponse>("/api/v1/auth/register", {
      method: "POST",
      body: JSON.stringify({ email, password }),
    }),

  login: (email: string, password: string): Promise<AuthResponse> =>
    request<AuthResponse>("/api/v1/auth/login", {
      method: "POST",
      body: JSON.stringify({ email, password }),
    }),

  listEvents: (token: string): Promise<EventSummary[]> =>
  request<EventSummary[]>("/api/v1/events", {}, token),

  listEventSeats: (
  eventId: number,
  page: number,
  size: number,
  token: string,
): Promise<SeatResponse[]> =>
  request<SeatResponse[]>(
    `/api/v1/events/${eventId}/seats?page=${page}&size=${size}`,
    {},
    token,
  ),

  holdSeat: (seatId: number, token: string): Promise<BookingResponse> =>
    request<BookingResponse>(
      "/api/v1/bookings/holds",
      { method: "POST", body: JSON.stringify({ seatId }) },
      token,
    ),

  confirmBooking: (bookingId: number, token: string): Promise<BookingResponse> =>
    request<BookingResponse>(
      `/api/v1/bookings/${bookingId}/confirm`,
      { method: "POST" },
      token,
    ),

  getBooking: (bookingId: number, token: string): Promise<BookingResponse> =>
    request<BookingResponse>(
      `/api/v1/bookings/${bookingId}`,
      {},
      token,
    ),
};