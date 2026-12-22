import { Component, ChangeDetectionStrategy, inject, output, signal, computed } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { CryptoScannerService, CryptoScanHit, CryptoScanMode, CRYPTO_SCAN_TF, MAX_COINS, MIN_VOLUME_USDT } from '../../services/crypto-scanner.service';
import { CurrencyService } from '../../services/currency.service';
import { TestedRateComponent } from '../../shared/tested-rate.component';

type Sig = 'STRONG BUY' | 'BUY' | 'SELL' | 'STRONG SELL';
const PREFS_KEY = 'tv_crypto_scan_prefs_v1';

/** "Scan all coins": runs the crypto call over the most traded Binance coins and shows only the strong setups. */
@Component({
  selector: 'app-crypto-scanner',
  imports: [TestedRateComponent, FormsModule],
  templateUrl: './crypto-scanner.component.html',
  // Same layout as the stock scanner.
  styleUrls: ['../stock-scanner/stock-scanner.component.scss'],
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class CryptoScannerComponent {
  scanner  = inject(CryptoScannerService);
  currency = inject(CurrencyService);

  /** Shows a result on the chart. */
  readonly openCall = output<CryptoScanHit>();

  readonly tfFor = CRYPTO_SCAN_TF;
  readonly maxCoins = MAX_COINS;
  /** The daily traded value a coin needs to be scanned, in millions of USDT. */
  readonly minVolumeM = MIN_VOLUME_USDT / 1_000_000;

  readonly signalOptions: { value: Sig; label: string }[] = [
    { value: 'STRONG BUY',  label: '🔥 Strong Buy' },
    { value: 'BUY',         label: '▲ Buy' },
    { value: 'SELL',        label: '▼ Sell' },
    { value: 'STRONG SELL', label: '🔻 Strong Sell' },
  ];

  readonly signals = signal<Sig[]>(['STRONG BUY']);
  readonly minConf = signal(75);
  mode: CryptoScanMode = 'SWING';

  readonly results = computed(() => {
    const want = this.signals(), min = this.minConf();
    return this.scanner.hits().filter(h => want.includes(h.call.signal as Sig) && h.call.confidence >= min);
  });

  readonly progressPct = computed(() => this.scanner.total() ? Math.round(this.scanner.done() / this.scanner.total() * 100) : 0);

  constructor() {
    try {
      const p = JSON.parse(localStorage.getItem(PREFS_KEY) || 'null');
      if (Array.isArray(p?.signals) && p.signals.length) this.signals.set(p.signals);
      if (typeof p?.minConf === 'number') this.minConf.set(p.minConf);
    } catch { /* use the defaults */ }
    this.mode = this.scanner.mode();
  }

  private savePrefs() {
    try { localStorage.setItem(PREFS_KEY, JSON.stringify({ signals: this.signals(), minConf: this.minConf() })); } catch { /* not saved */ }
  }

  toggleSignal(s: Sig) {
    const cur = this.signals();
    const next = cur.includes(s) ? cur.filter(x => x !== s) : [...cur, s];
    if (next.length) { this.signals.set(next); this.savePrefs(); }
  }
  setMinConf(v: number) { this.minConf.set(+v); this.savePrefs(); }

  /** Coin count for the button: the loaded list, or "all" before the first scan loads it. */
  coinCount(): string {
    const n = this.scanner.universeSize();
    return n ? String(n) : 'all';
  }

  scan() { this.scanner.start(this.mode); }

  price(usd: number): string { return this.currency.formatPrice(usd); }

  /** 24-hour traded value, short: $1.2B, $85M. */
  vol(usd: number): string {
    if (!usd) return '';
    if (usd >= 1e9) return `$${(usd / 1e9).toFixed(1)}B`;
    if (usd >= 1e6) return `$${Math.round(usd / 1e6)}M`;
    return `$${Math.round(usd / 1e3)}K`;
  }

  ago(ts: number | null): string {
    if (!ts) return '';
    const min = Math.round((Date.now() - ts) / 60_000);
    if (min < 1) return 'just now';
    if (min < 60) return `${min} min ago`;
    const h = Math.round(min / 60);
    return h < 24 ? `${h} h ago` : `${Math.round(h / 24)} d ago`;
  }

  /** Scan results go stale as candles close: past two candles of the scan's timeframe, suggest a new scan. */
  stale(): boolean {
    const at = this.scanner.finishedAt();
    if (!at || this.scanner.running()) return false;
    const tfMin = this.scanner.mode() === 'SWING' ? 240 : 15;
    return Date.now() - at > 2 * tfMin * 60_000;
  }

  sigClass(s: string) { return s.includes('BUY') ? 'buy' : 'sell'; }
}
