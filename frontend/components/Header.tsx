"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { LogOut, Ticket } from "lucide-react";
import { useAuth } from "./AuthProvider";

export function Header() {
  const { email, logout, isReady } = useAuth();
  const router = useRouter();

  const handleLogout = () => {
    logout();
    router.push("/login");
  };

  return (
    <header className="border-b border-slate-200 bg-white">
      <div className="mx-auto flex max-w-6xl items-center justify-between px-4 py-3 sm:px-6">
        <Link
          href="/events"
          className="flex items-center gap-2 text-lg font-semibold text-slate-900 hover:text-slate-700"
        >
          <Ticket className="h-5 w-5" />
          <span>SeatForge</span>
        </Link>

        {isReady && email && (
          <div className="flex items-center gap-3">
            <span className="hidden text-sm text-slate-600 sm:inline">
              {email}
            </span>
            <button
              onClick={handleLogout}
              className="flex items-center gap-1 rounded-md border border-slate-300 bg-white px-2.5 py-1.5 text-sm text-slate-700 hover:bg-slate-50 active:bg-slate-100"
            >
              <LogOut className="h-4 w-4" />
              <span className="hidden sm:inline">Sign out</span>
            </button>
          </div>
        )}
      </div>
    </header>
  );
}
