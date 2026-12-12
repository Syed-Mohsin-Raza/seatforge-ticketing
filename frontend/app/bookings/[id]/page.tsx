"use client";

import { use, useEffect, useState, Suspense } from "react";
import { useRouter } from "next/navigation";
import { ArrowLeft, Check, Loader2 } from "lucide-react";
import { api, ApiError } from "@/lib/api";
import { useAuth } from "@/components/AuthProvider";
import { Header } from "@/components/Header";
import type { BookingResponse } from "@/lib/types";

function BookingDetailContent({ params }: { params: Promise<{ id: string }> }) {
  const { id } = use(params);
  const bookingId = Number(id);

  const { token, isReady } = useAuth();
  const router = useRouter();

  const [booking, setBooking] = useState<BookingResponse | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [confirming, setConfirming] = useState(false);

  useEffect(() => {
    if (!isReady) return;
    if (!token) {
      router.replace("/login");
      return;
    }
    api
      .getBooking(bookingId, token)
      .then(setBooking)
      .catch((err) => {
        if (err instanceof ApiError && err.status === 401) {
          router.replace("/login");
        } else {
          setError(
            err instanceof ApiError ? err.message : "Failed to load booking.",
          );
        }
      });
  }, [bookingId, token, isReady, router]);

  const handleConfirm = async () => {
    if (!token) return;
    setError(null);
    setConfirming(true);
    try {
      const updated = await api.confirmBooking(bookingId, token);
      setBooking(updated);
    } catch (err) {
      if (err instanceof ApiError && err.status === 402) {
        setError("Payment failed. Try again or pick another seat.");
      } else if (err instanceof ApiError && err.status === 409) {
        setError(`${err.message}. Please pick another seat.`);
      } else if (err instanceof ApiError && err.status === 503) {
        setError("The payment service is temporarily unavailable. Please try again in a moment.");
      } else if (err instanceof ApiError) {
        setError(err.message);
      } else {
        setError("Network error.");
      }
    } finally {
      setConfirming(false);
    }
  };

  if (error && !booking) {
    return (
      <div className="min-h-screen">
        <Header />
        <main className="mx-auto max-w-2xl px-4 py-12 sm:px-6">
          <p className="rounded-md border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-700">
            {error}
          </p>
          <button
            onClick={() => {
              router.refresh(); // First invalidate the current route's client cache
              router.push("/events"); // Then navigate
            }}
            className="mt-4 flex items-center gap-1 text-sm text-slate-600 hover:text-slate-900"
          >
            <ArrowLeft className="h-4 w-4" />
            Back to events
          </button>
        </main>
      </div>
    );
  }

  if (!booking) {
    return (
      <div className="min-h-screen">
        <Header />
        <main className="mx-auto max-w-2xl px-4 py-12 sm:px-6">
          <div className="flex items-center gap-2 text-sm text-slate-500">
            <Loader2 className="h-4 w-4 animate-spin" />
            Loading booking...
          </div>
        </main>
      </div>
    );
  }

  return (
    <div className="min-h-screen">
      <Header />
      <main className="mx-auto max-w-2xl px-4 py-8 sm:px-6 sm:py-12">
        <button
          onClick={() => {
            router.refresh(); // First invalidate the current route's client cache
            router.push("/events"); // Then navigate
          }}
          className="mb-6 flex items-center gap-1 text-sm text-slate-600 hover:text-slate-900"
        >
          <ArrowLeft className="h-4 w-4" />
          All events
        </button>

        <div className="rounded-lg border border-slate-200 bg-white p-6 sm:p-8">
          <h1 className="text-2xl font-semibold text-slate-900">
            {booking.status === "CONFIRMED" ? "Booking confirmed" : "Seat held"}
          </h1>

          <dl className="mt-6 space-y-3 text-sm">
            <div className="flex justify-between">
              <dt className="text-slate-500">Booking</dt>
              <dd className="font-medium text-slate-900">#{booking.id}</dd>
            </div>
            <div className="flex justify-between">
              <dt className="text-slate-500">Seat</dt>
              <dd className="font-medium text-slate-900">#{booking.seatId}</dd>
            </div>
            <div className="flex justify-between">
              <dt className="text-slate-500">Status</dt>
              <dd className="font-medium text-slate-900">{booking.status}</dd>
            </div>
            {booking.holdExpiresAt && booking.status === "HELD" && (
              <div className="flex justify-between">
                <dt className="text-slate-500">Hold expires</dt>
                <dd className="font-medium text-slate-900">
                  {new Date(booking.holdExpiresAt).toLocaleTimeString()}
                </dd>
              </div>
            )}
            {booking.paymentAuthorizationId && (
              <div className="flex justify-between">
                <dt className="text-slate-500">Payment</dt>
                <dd className="font-medium text-slate-900">
                  {booking.paymentAuthorizationId.slice(0, 20)}...
                </dd>
              </div>
            )}
          </dl>

          {error && (
            <p className="mt-6 rounded-md border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-700">
              {error}
            </p>
          )}

          {booking.status === "HELD" && (
            <button
              onClick={handleConfirm}
              disabled={confirming}
              className="mt-6 flex w-full items-center justify-center gap-2 rounded-md bg-slate-900 px-4 py-2.5 text-sm font-medium text-white hover:bg-slate-800 disabled:opacity-60"
            >
              {confirming ? (
                <>
                  <Loader2 className="h-4 w-4 animate-spin" />
                  Confirming...
                </>
              ) : (
                <>
                  <Check className="h-4 w-4" />
                  Confirm and pay
                </>
              )}
            </button>
          )}

          {booking.status === "CONFIRMED" && (
            <p className="mt-6 flex items-center gap-2 rounded-md border border-emerald-200 bg-emerald-50 px-3 py-2 text-sm text-emerald-800">
              <Check className="h-4 w-4" />
              Your seat is booked. See you there.
            </p>
          )}
        </div>
      </main>
    </div>
  );
}

export default function BookingDetailPage({
  params,
}: {
  params: Promise<{ id: string }>;
}) {
  return (
    <Suspense fallback={<BookingPageFallback />}>
      <BookingDetailContent params={params} />
    </Suspense>
  );
}

function BookingPageFallback() {
  return (
    <div className="min-h-screen">
      <Header />
      <main className="mx-auto max-w-2xl px-4 py-12 sm:px-6">
        <div className="flex items-center gap-2 text-sm text-slate-500">
          <Loader2 className="h-4 w-4 animate-spin" />
          Loading booking...
        </div>
      </main>
    </div>
  );
}
