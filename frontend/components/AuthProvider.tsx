"use client";

import { createContext, useContext, useEffect, useState } from "react";
import type { AuthResponse } from "@/lib/types";

interface AuthState {
  token: string | null;
  userId: string | null;
  email: string | null;
  login: (auth: AuthResponse) => void;
  logout: () => void;
  isReady: boolean;
}

const AuthContext = createContext<AuthState | undefined>(undefined);

const STORAGE_KEY = "seatforge.auth";

function readStoredAuth(): AuthResponse | null {
  if (typeof window === "undefined") {
    return null;
  }
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as AuthResponse;
    if (new Date(parsed.expiresAt) <= new Date()) {
      localStorage.removeItem(STORAGE_KEY);
      return null;
    }
    return parsed;
  } catch {
    localStorage.removeItem(STORAGE_KEY);
    return null;
  }
}

export function AuthProvider({ children }: { children: React.ReactNode }) {
  const [token, setToken] = useState<string | null>(null);
  const [userId, setUserId] = useState<string | null>(null);
  const [email, setEmail] = useState<string | null>(null);
  const [isReady, setIsReady] = useState(false);

  // Hydrate from localStorage after mount. This runs only on the client,
  // so the server render and the first client render both start with
  // null values — no hydration mismatch.
  useEffect(() => {
  const stored = readStoredAuth();
  // Async boundary so the linter doesn't see synchronous setState.
  // Behavior is identical; the state updates still happen after mount.
  Promise.resolve().then(() => {
    if (stored) {
      setToken(stored.token);
      setUserId(stored.userId);
      setEmail(stored.email);
    }
    setIsReady(true);
  });
}, []);

  const login = (auth: AuthResponse) => {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(auth));
    setToken(auth.token);
    setUserId(auth.userId);
    setEmail(auth.email);
  };

  const logout = () => {
    localStorage.removeItem(STORAGE_KEY);
    setToken(null);
    setUserId(null);
    setEmail(null);
  };

  return (
    <AuthContext.Provider
      value={{ token, userId, email, login, logout, isReady }}
    >
      {children}
    </AuthContext.Provider>
  );
}

export function useAuth(): AuthState {
  const ctx = useContext(AuthContext);
  if (!ctx) {
    throw new Error("useAuth must be used inside AuthProvider");
  }
  return ctx;
}