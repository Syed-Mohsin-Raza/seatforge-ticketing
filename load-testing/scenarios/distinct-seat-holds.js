import http from "k6/http";
import { fail } from "k6";
import { Counter, Trend } from "k6/metrics";

// Each VU is one registered user holding its own slice of free seats through the real API.
// Every request creates a hold and therefore publishes one event.
//
//   k6 run -e SEAT_IDS=1,2,3,... -e USERS=20 load-testing/scenarios/distinct-seat-holds.js
//
// Local, single-machine numbers: useful for comparing configurations, not as capacity figures.

http.setResponseCallback(http.expectedStatuses(200, 201));

const BASE = __ENV.BASE_URL || "http://localhost:8080";
const USERS = Number(__ENV.USERS || 20);
const SEAT_IDS = (__ENV.SEAT_IDS || "")
  .split(",")
  .map((s) => s.trim())
  .filter((s) => s.length > 0)
  .map(Number);
const PER_VU = Math.floor(SEAT_IDS.length / USERS);

if (PER_VU < 1) {
  throw new Error("SEAT_IDS must contain at least USERS free seat ids");
}

const holdCreated = new Counter("hold_created");
const holdUnexpected = new Counter("hold_unexpected");
const holdLatency = new Trend("hold_latency", true);

export const options = {
  setupTimeout: "3m",
  scenarios: {
    holds: {
      executor: "per-vu-iterations",
      vus: USERS,
      iterations: PER_VU,
      maxDuration: "5m",
    },
  },
  thresholds: {
    hold_unexpected: ["count==0"],
    hold_created: [`count==${USERS * PER_VU}`],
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
        email: `holds-${runId}-${i}@example.test`,
        password: "holds-password-123",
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
  const seatId = SEAT_IDS[(__VU - 1) * PER_VU + __ITER];
  const res = http.post(
    `${BASE}/api/v1/bookings/holds`,
    JSON.stringify({ seatId }),
    { headers: { ...JSON_HEADERS, Authorization: `Bearer ${data.tokens[__VU - 1]}` } }
  );

  holdLatency.add(res.timings.duration);
  if (res.status === 201) {
    holdCreated.add(1);
  } else {
    holdUnexpected.add(1);
    console.error(`seat ${seatId}: unexpected ${res.status} ${res.body}`);
  }
}