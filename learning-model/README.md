# Learning model code

Python used to train and test the app's models. **The app never runs these files.** It reads only the
finished model, `tradevision-backend/src/main/resources/rules/stock-model.json`.

This branch is kept apart on purpose: do not merge it into dev, main or release.

Needs Python 3 with `numpy` and `pandas`, and `curl` for the download.

## monthly-stocks: the "Trained model" on Track Record

Run from inside `monthly-stocks`:

1. `mkdir bhav` then `python 1_download_prices.py`: NSE's public end-of-day files since 2012. Change the last date in the script first.
2. `python 2_prepare_prices.py`: joins renamed companies (`e.csv` is NSE's symbol-change list) and adjusts for splits.
3. `python run.py build` tests on 2016 to 2021; `python run.py final` tests on 2022 to 2026. Each year is predicted by a model trained only on earlier years.
4. `python 4_export_model.py`: trains on everything and writes `model.json`, which replaces `stock-model.json` in the app.

`model.py` holds the learning code: gradient-boosted decision trees and a ridge regression, in plain numpy.

## bot-calls: can a model that keeps relearning pick the better bot calls?

Tested 23 December 2026. The app's own call engine was replayed over past prices (`ScratchCallDumpTest.java`,
run from the backend's test folder), giving about 230,000 stock buy calls (2012 to 2026) and 350,000 crypto buy
calls (16 coins, two years). The model relearned every six months (stocks) or two months (crypto), only from
calls that had already finished, and was judged on the calls that came next.

| Buy calls, after costs | Every call | Model's best 10% |
|---|---|---|
| Stocks, swing, bot's stop and target | +0.05% a call | +2.16% a call |
| Crypto 15m | -0.33% | -0.24% |
| Crypto 30m | -0.35% | -0.44% |
| Crypto 1h | -0.47% | -0.38% |
| Crypto 4h | -0.68% | -0.44% |

One account of 2.5 lakh rupees with 15 slots, mid-2016 to 2026, a year after charges: calls of 70%+ confidence
+1.0% (worst fall 46%), the model's best 10% +11.9% (worst fall 29%), a NIFTY 50 fund +12.7% (worst fall 36%).

Corrected 26 December 2026: `account.py` used to count a stock sold during a day as already sold at that morning's
open, which gave -3.1% and +12.8%. The conclusion below is the same.

So the model helps the stock bot's swing calls a lot, but only level with NIFTY, and does not make crypto calls
profitable. The replay leaves out the bot's market filters and its early exit on a sell call. Several versions
were looked at, so expect less than these figures.

Order: `1_export_stocks.py ../monthly-stocks/px.npz stk`, `1_download_crypto.py` (inside `multi`), the Java dump
into `out`, then `study.py`, `hard.py` (stops that gap, vanished companies) and `account.py`.
