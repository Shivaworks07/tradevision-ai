import { Injectable, inject } from '@angular/core';
import { Subscription, interval } from 'rxjs';
import { AuthService } from './auth.service';
import { LiveDataService } from './live-data.service';
import { TaEngineService } from './ta-engine.service';
import { NotificationService } from './notification.service';

/** A chart the user was looking at, to be watched after they leave it. */
export interface FollowedChart {
  symbol:   string;
  binance:  string;
  interval: string;
}

/**
 * Watches for signal changes while the app is open, whichever screen is showing: every
 * crypto pair on the watchlist, and the last chart viewed on the crypto page. The first
 * look at a chart only records its signal; later changes raise the alert.
 */
@Injectable({ providedIn: 'root' })
export class SignalAlertService {
  private auth     = inject(AuthService);
  private liveData = inject(LiveDataService);
  private ta       = inject(TaEngineService);
  private notif    = inject(NotificationService);

  private timer?: Subscription;
  private followed?: FollowedChart;
  private lastSignal = new Map<string, string>();
  private cryptoPageOpen: () => boolean = () => false;

  /** Starts checking every two minutes. The crypto page raises its own alerts while it is open. */
  start(cryptoPageOpen: () => boolean) {
    this.stop();
    this.cryptoPageOpen = cryptoPageOpen;
    this.check();
    this.timer = interval(120000).subscribe(() => this.check());
  }

  stop() {
    this.timer?.unsubscribe();
    this.timer = undefined;
    this.lastSignal.clear();
  }

  follow(chart: FollowedChart) {
    this.followed = chart;
  }

  check() {
    const user = this.auth.currentUser();
    if (!user) return;
    const charts = new Map<string, FollowedChart>();
    for (const symbol of Array.from(user.favoriteCryptos || [])) {
      const binance = symbol.includes('USDT') ? symbol : symbol + 'USDT';
      charts.set(`${binance}:1h`, { symbol, binance, interval: '1h' });
    }
    const f = this.followed;
    if (f && !this.cryptoPageOpen() && !charts.has(`${f.binance}:${f.interval}`)) {
      charts.set(`${f.binance}:${f.interval}`, f);
    }
    charts.forEach((chart, key) => this.checkChart(key, chart));
  }

  private checkChart(key: string, chart: FollowedChart) {
    this.liveData.getCryptoKlinesOnce(chart.binance, chart.interval, 150).subscribe(candles => {
      if (!candles.length) return;
      const call = this.ta.analyze(candles, chart.symbol, chart.interval, 'CRYPTO');
      const previous = this.lastSignal.get(key);
      this.lastSignal.set(key, call.signal);
      if (previous && previous !== call.signal && call.direction !== 'WAIT') {
        this.notif.notifySignalChange(chart.symbol, previous, call.signal, call.confidence,
          candles[candles.length - 1].close, 'CRYPTO');
      }
    });
  }
}
