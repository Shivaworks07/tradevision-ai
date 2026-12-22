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
