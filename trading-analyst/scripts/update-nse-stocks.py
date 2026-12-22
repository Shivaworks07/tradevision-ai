#!/usr/bin/env python3
"""Rebuilds src/assets/nse-stocks.json, the stock lists the scanner can run over.

Reads NSE's official lists:
  - every listed company: https://nsearchives.nseindia.com/content/equities/EQUITY_L.csv
  - the NIFTY 500 (with its industry): https://www.niftyindices.com/IndexConstituent/ind_nifty500list.csv

Run from trading-analyst/ every month or two, when companies list, rename or merge:
    python3 scripts/update-nse-stocks.py
or with files already downloaded:
    python3 scripts/update-nse-stocks.py EQUITY_L.csv ind_nifty500list.csv

"All NSE" keeps the main-segment (EQ series) stocks; trade-for-trade (BE, BZ) ones can't be
traded intraday and are mostly illiquid. Every NIFTY 500 stock is kept whatever its series.
"""
import csv, datetime, io, json, re, sys, urllib.request
from pathlib import Path

EQUITY_URL = "https://nsearchives.nseindia.com/content/equities/EQUITY_L.csv"
NIFTY500_URL = "https://www.niftyindices.com/IndexConstituent/ind_nifty500list.csv"
OUT = Path(__file__).resolve().parent.parent / "src" / "assets" / "nse-stocks.json"

# NIFTY's industry names, shortened to fit a result row.
SECTOR = {
    "Financial Services": "Finance", "Information Technology": "IT",
    "Fast Moving Consumer Goods": "FMCG", "Automobile and Auto Components": "Auto",
    "Oil Gas & Consumable Fuels": "Oil & Gas", "Metals & Mining": "Metals",
    "Media Entertainment & Publication": "Media",
}


def read(source: str) -> list[dict]:
    if source.startswith("https://"):
        req = urllib.request.Request(source, headers={"User-Agent": "Mozilla/5.0", "Accept": "text/csv,*/*"})
        with urllib.request.urlopen(req, timeout=60) as r:
            text = r.read().decode("utf-8-sig")
    else:
        text = Path(source).read_text(encoding="utf-8-sig")
    rows = list(csv.DictReader(io.StringIO(text)))
    return [{k.strip(): (v or "").strip() for k, v in row.items() if k} for row in rows]


def short_name(name: str) -> str:
    return re.sub(r"\s+(Limited|Ltd\.?)$", "", name.strip(), flags=re.I)


def main(argv: list[str]) -> None:
    equity = read(argv[0] if len(argv) > 0 else EQUITY_URL)
    nifty500 = read(argv[1] if len(argv) > 1 else NIFTY500_URL)
    if len(equity) < 1000 or len(nifty500) < 450:
        sys.exit(f"Lists look incomplete ({len(equity)} companies, {len(nifty500)} in NIFTY 500); not written.")

    sector = {r["Symbol"]: SECTOR.get(r["Industry"], r["Industry"]) for r in nifty500}
    stocks: dict[str, list] = {}
    for r in equity:
        sym = r["SYMBOL"]
        if r["SERIES"] == "EQ" or sym in sector:
            stocks[sym] = [sym, short_name(r["NAME OF COMPANY"]), sector.get(sym, ""), 1 if sym in sector else 0]
    for r in nifty500:  # a NIFTY 500 stock missing from the company list (renamed the same day)
        stocks.setdefault(r["Symbol"], [r["Symbol"], short_name(r["Company Name"]), sector[r["Symbol"]], 1])

    rows = sorted(stocks.values(), key=lambda s: s[0])
    out = {
        "updated": datetime.date.today().isoformat(),
        "source": "NSE EQUITY_L.csv and the NIFTY 500 list",
        "columns": ["symbol", "name", "sector", "inNifty500"],
        "stocks": rows,
    }
    OUT.write_text(json.dumps(out, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    print(f"{OUT}: {len(rows)} stocks, {sum(s[3] for s in rows)} in the NIFTY 500")


if __name__ == "__main__":
    main(sys.argv[1:])
