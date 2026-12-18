// k6 load test for TradeVision: read-only, never places an order or changes settings.
//
//   k6 run -e BASE_URL=http://localhost:8080 load/k6-smoke.js
//   k6 run -e BASE_URL=https://staging.example -e TOKEN=<access token of a test user> load/k6-smoke.js
//
// Without TOKEN only the public endpoints are hit. With TOKEN (a test user's access token, never
// a real trader's) the signed-in pages are read too. Sized for the app's real use (a handful of
// people with the app open): 10 virtual users at most. Run it against staging or a local copy,
// not production during NSE hours, and remember that the app's rate limits apply.
import http from 'k6/http';
import { check, sleep } from 'k6';

const BASE = (__ENV.BASE_URL || 'http://localhost:8080').replace(/\/$/, '');
const TOKEN = __ENV.TOKEN || '';

export const options = {
  stages: [
    { duration: '30s', target: 5 },
    { duration: '2m', target: 10 },
    { duration: '30s', target: 0 },
  ],
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{kind:public}': ['p(95)<500'],
    'http_req_duration{kind:signed_in}': ['p(95)<1500'],
  },
};

function get(path, kind, headers) {
  const res = http.get(BASE + path, { headers, tags: { kind, name: path } });
  check(res, { [`${path} is 200`]: r => r.status === 200 });
  return res;
}

export default function () {
  get('/actuator/health/liveness', 'public');
  get('/', 'public');

  if (TOKEN) {
    const auth = { Authorization: `Bearer ${TOKEN}` };
    get('/api/user/profile', 'signed_in', auth);
    get('/api/calls/recent', 'signed_in', auth);
    get('/api/stock-bot', 'signed_in', auth);
    get('/api/stocks/symbols/search?q=SBIN', 'signed_in', auth);
  }
  sleep(1 + Math.random() * 2);   // a person reading the page, not a tight loop
}
