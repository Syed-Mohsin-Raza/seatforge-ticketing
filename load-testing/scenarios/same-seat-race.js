import http from "k6/http";
import { fail } from "k6";
import { Counter } from "k6/metrics";

http.setResponseCallback(http.expectedStatuses(200, 201, 409));

// Every VU is a different user racing every VU for the same seats, in the same order.
// For S seats the only correct outcome is exactly S created holds and S*(USERS-1) conflicts.
//
//   k6 run -e SEAT_IDS=101,102,103 -e USERS=100 load-testing/scenarios/same-seat-race.js

const BASE = __ENV.BASE_URL || "http://localhost:8080";
const USERS = Number(__ENV.USERS || 100);
const SEAT_IDS = (__ENV.SEAT_IDS || "")
  .split(",")
  .map((s) => s.trim())
  .filter((s) => s.length > 0)
  .map(Number);

if (SEAT_IDS.length === 0) {
  throw new Error("Set SEAT_IDS to a comma-separated list of free seat ids");
}

const holdCreated = new Counter("hold_created");
const holdConflict = new Counter("hold_conflict");
const holdUnexpected = new Counter("hold_unexpected");

export const options = {
  setupTimeout: "3m",
  scenarios: {
    race: {
      executor: "per-vu-iterations",
      vus: USERS,
      iterations: SEAT_IDS.length,
      maxDuration: "3m",
    },
  },
  thresholds: {
    hold_unexpected: ["count==0"],
    hold_created: [`count==${SEAT_IDS.length}`],
  },
};

const JSON_HEADERS = { "Content-Type": "application/json" };

export function setup() {
  const runId = Date.now();
  const tokens = [];
  for (let i = 0; i < USERS; i++) {
    const res = http.post(
      `${BASE}/api/v1/auth/register`,
      JSON.stringify({
        email: `race-${runId}-${i}@example.test`,
        password: "race-password-123",
      }),
      { headers: JSON_HEADERS }
    );
    if (res.status !== 200) {
      fail(`register failed: ${res.status} ${res.body}`);
    }
    tokens.push(res.json("token"));
  }
  return { tokens };
}

export default function (data) {
  const seatId = SEAT_IDS[__ITER];
  const token = data.tokens[__VU - 1];

  const res = http.post(
    `${BASE}/api/v1/bookings/holds`,
    JSON.stringify({ seatId }),
    { headers: { ...JSON_HEADERS, Authorization: `Bearer ${token}` } }
  );

  if (res.status === 201) {
    holdCreated.add(1);
  } else if (res.status === 409) {
    holdConflict.add(1);
  } else {
    holdUnexpected.add(1);
    console.error(`seat ${seatId}: unexpected ${res.status} ${res.body}`);
  }
}