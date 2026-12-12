"use client";

import { use, useEffect, useState, Suspense } from "react";
import { useRouter } from "next/navigation";
import { ArrowLeft, Loader2 } from "lucide-react";
import { api, ApiError } from "@/lib/api";
import { useAuth } from "@/components/AuthProvider";
import { Header } from "@/components/Header";
import type { BookingResponse, SeatResponse } from "@/lib/types";

const SEAT_PAGE_SIZE = 200;

function EventSeatContent({ params }: { params: Promise<{ id: string }> }) {
  const { id } = use(params);
  const eventId = Number(id);

  const { token, isReady } = useAuth();
  const router = useRouter();

  const [seats, setSeats] = useState<SeatResponse[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [holding, setHolding] = useState<number | null>(null);

  useEffect(() => {
    if (!isReady) return;
    if (!token) {
      router.replace("/login");
      return;
    }

    let cancelled = false;
    api
      .listEventSeats(eventId, 0, SEAT_PAGE_SIZE, token)
      .then((data) => {
        if (!cancelled) setSeats(data);
      })
      .catch((err) => {
        if (cancelled) return;
        if (err instanceof ApiError && err.status === 401) {
          router.replace("/login");
        } else {
          setError(
            err instanceof ApiError ? err.message : "Failed to load seats.",
          );
        }
      });

    return () => {
      cancelled = true;
    };
  }, [eventId, token, isReady, router]);

  useEffect(() => {
    if (!token) return;

    const refetch = () => {
      api
        .listEventSeats(eventId, 0, SEAT_PAGE_SIZE, token)
        .then((data) => setSeats(data))
        .catch(() => {
          /* Handle errors */
        });
    };

    window.addEventListener("popstate", refetch);
    return () => window.removeEventListener("popstate", refetch);
  }, [eventId, token]);

  const handleHold = async (seatId: number) => {
    if (!token) return;
    setError(null);
    setHolding(seatId);
    try {
      const booking: BookingResponse = await api.holdSeat(seatId, token);
      router.push(`/bookings/${booking.id}`);
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        setError("That seat is already held or booked. Pick another.");
      } else if (err instanceof ApiError && err.status === 503) {
        setError("Seat reservation is temporarily unavailable. Please try again in a moment.");
      } else if (err instanceof ApiError) {
        setError(err.message);
      } else {
        setError("Network error.");
      }
    } finally {
      setHolding(null);
    }
  };

  return (
    <div className="min-h-screen">
      <Header />
      <main className="mx-auto max-w-6xl px-4 py-8 sm:px-6 sm:py-12">
        <button
          onClick={() => router.push("/events")}
          className="mb-6 flex items-center gap-1 text-sm text-slate-600 hover:text-slate-900"
        >
          <ArrowLeft className="h-4 w-4" />
          All events
        </button>

        <h1 className="text-2xl font-semibold text-slate-900 sm:text-3xl">
          Choose a seat
        </h1>
        <p className="mt-1 text-sm text-slate-600">
          Seats are held for 10 minutes after you pick one.
        </p>

        {error && (
          <p className="mt-4 rounded-md border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-700">
            {error}
          </p>
        )}

        {seats === null && !error && (
          <div className="mt-8 flex items-center gap-2 text-sm text-slate-500">
            <Loader2 className="h-4 w-4 animate-spin" />
            Loading seats...
          </div>
        )}

        {seats !== null && seats.length === 0 && (
          <p className="mt-8 text-sm text-slate-500">
            No seats for this event.
          </p>
        )}

        {seats !== null && seats.length > 0 && (
          <div className="mt-8 grid grid-cols-6 gap-2 sm:grid-cols-10 md:grid-cols-12 lg:grid-cols-16">
            {seats.map((seat) => {
              const disabled =
                seat.status !== "AVAILABLE" || holding === seat.id;
              const baseClass =
                "flex aspect-square items-center justify-center rounded-md border text-xs font-medium transition";
              const statusClass =
                seat.status === "AVAILABLE"
                  ? "border-slate-300 bg-white text-slate-700 hover:border-slate-900 hover:bg-slate-100"
                  : seat.status === "HELD"
                    ? "border-amber-300 bg-amber-50 text-amber-800 cursor-not-allowed"
                    : "border-slate-300 bg-slate-200 text-slate-500 cursor-not-allowed";

              return (
                <button
                  key={seat.id}
                  onClick={() => handleHold(seat.id)}
                  disabled={disabled}
                  className={`${baseClass} ${statusClass}`}
                  title={`${seat.section}-${seat.rowLabel}-${seat.seatNumber}`}
                >
                  {holding === seat.id ? (
                    <Loader2 className="h-3 w-3 animate-spin" />
                  ) : (
                    seat.seatNumber
                  )}
                </button>
              );
            })}
          </div>
        )}
      </main>
    </div>
  );
}

export default function EventSeatPage({
  params,
}: {
  params: Promise<{ id: string }>;
}) {
  return (
    <Suspense fallback={<SeatPageFallback />}>
      <EventSeatContent params={params} />
    </Suspense>
  );
}

function SeatPageFallback() {
  return (
    <div className="min-h-screen">
      <Header />
      <main className="mx-auto max-w-6xl px-4 py-8 sm:px-6 sm:py-12">
        <div className="flex items-center gap-2 text-sm text-slate-500">
          <Loader2 className="h-4 w-4 animate-spin" />
          Loading seats...
        </div>
      </main>
    </div>
  );
}
