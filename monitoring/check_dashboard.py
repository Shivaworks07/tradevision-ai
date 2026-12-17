#!/usr/bin/env python3
"""Runs every dashboard panel's query through Grafana and fails if any returns no data.

Usage: GRAFANA_PASSWORD=... python3 check_dashboard.py   (stack and backend running)
"""
import base64, json, os, sys, time, urllib.request

AUTH = "Basic " + base64.b64encode(f"admin:{os.environ['GRAFANA_PASSWORD']}".encode()).decode()


def call(path, body=None):
    request = urllib.request.Request("http://localhost:3000" + path,
        data=json.dumps(body).encode() if body else None,
        headers={"Authorization": AUTH, "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=10) as response:
        return json.load(response)


def has_data(panel):
    for target in panel["targets"]:
        query = {"refId": "A", "datasource": panel["datasource"], "expr": target["expr"],
                 "range": True, "intervalMs": 15000, "maxDataPoints": 100}
        result = call("/api/ds/query", {"queries": [query], "from": "now-5m", "to": "now"})["results"]["A"]
        frames = result.get("frames", [])
        if result.get("error") or not any(v for f in frames for v in f["data"]["values"]):
            return False
    return True


panels = call("/api/dashboards/uid/tradevision")["dashboard"]["panels"]
if not panels:
    sys.exit("The dashboard has no panels.")
deadline = time.time() + 180
while True:
    failing = []
    for panel in panels:
        try:
            if not has_data(panel):
                failing.append(panel["title"])
        except OSError as e:
            failing.append(f"{panel['title']} ({e})")
    if not failing:
        print(f"All {len(panels)} panels return data. Grafana {call('/api/health')['version']}.")
        break
    if time.time() > deadline:
        sys.exit("No data for: " + ", ".join(failing))
    time.sleep(5)
