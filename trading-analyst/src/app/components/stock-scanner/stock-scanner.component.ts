import { Component, ChangeDetectionStrategy, inject, output, signal, computed } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { StockScannerService, ScanHit, ScanMode, ScanUniverse, STOCKS_PER_MINUTE } from '../../services/stock-scanner.service';
import { MarketHoursService } from '../../services/market-hours.service';
import { openingRangeComplete, OrbStatus } from '../../services/opening-range';
import { formatInr } from '../../shared/format';
import { TestedRateComponent } from '../../shared/tested-rate.component';

type Sig = 'STRONG BUY' | 'BUY' | 'SELL' | 'STRONG SELL';
const PREFS_KEY = 'tv_scan_prefs_v1';

/** "Scan all stocks": runs the stock call over the whole list and shows only the strong setups. */
@Component({
  selector: 'app-stock-scanner',
  imports: [TestedRateComponent, FormsModule],
  templateUrl: './stock-scanner.component.html',
  styleUrls: ['./stock-scanner.component.scss'],
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class StockScannerComponent {
  scanner = inject(StockScannerService);
  hours   = inject(MarketHoursService);

  /** Opens the full analysis for a result. */
  readonly openCall = output<ScanHit>();

  readonly signalOptions: { value: Sig; label: string }[] = [
    { value: 'STRONG BUY',  label: '🔥 Strong Buy' },
    { value: 'BUY',         label: '▲ Buy' },
    { value: 'SELL',        label: '▼ Sell' },
    { value: 'STRONG SELL', label: '🔻 Strong Sell' },
  ];

  readonly signals = signal<Sig[]>(['STRONG BUY']);
  readonly minConf = signal(75);
  mode: ScanMode = 'SWING';
  universe: ScanUniverse = 'NIFTY500';
  expanded = false;

  readonly universeOptions: { value: ScanUniverse; label: string; help: string }[] = [
    { value: 'POPULAR',  label: 'Popular',   help: 'The app\'s own list of well-known stocks' },
    { value: 'NIFTY500', label: 'NIFTY 500', help: 'The 500 largest NSE companies' },
    { value: 'ALL',      label: 'All NSE',   help: 'Every stock in NSE\'s main segment, small ones included' },
  ];

  readonly results = computed(() => {
    const want = this.signals(), min = this.minConf();
    // Opening-range scans list every breakout; the signal filters are for the call scans.
    if (this.scanner.mode() === 'ORB') return this.scanner.hits().filter(h => !!h.orb);
    return this.scanner.hits().filter(h => want.includes(h.call.signal as Sig) && h.call.confidence >= min);
  });

  readonly progressPct = computed(() => this.scanner.total() ? Math.round(this.scanner.done() / this.scanner.total() * 100) : 0);

  constructor() {
    try {
      const p = JSON.parse(localStorage.getItem(PREFS_KEY) || 'null');
      if (Array.isArray(p?.signals) && p.signals.length) this.signals.set(p.signals);
      if (typeof p?.minConf === 'number') this.minConf.set(p.minConf);
      if (['POPULAR', 'NIFTY500', 'ALL'].includes(p?.universe)) this.universe = p.universe;
    } catch { /* use the defaults */ }
    this.expanded = this.scanner.hits().length > 0 || this.scanner.running();
    this.mode = this.scanner.mode();
    this.scanner.loadLists();
  }

  private savePrefs() {
    try { localStorage.setItem(PREFS_KEY, JSON.stringify({ signals: this.signals(), minConf: this.minConf(), universe: this.universe })); } catch { /* not saved */ }
  }

  toggleSignal(s: Sig) {
    const cur = this.signals();
    const next = cur.includes(s) ? cur.filter(x => x !== s) : [...cur, s];
    if (next.length) { this.signals.set(next); this.savePrefs(); }
  }
  setMinConf(v: number) { this.minConf.set(+v); this.savePrefs(); }
  setUniverse(u: ScanUniverse) { this.universe = u; this.savePrefs(); }

  /** "500" or "2,461"; "…" while the list loads. */
  count(u: ScanUniverse): string {
    const n = this.scanner.sizeOf(u);
    return n === null ? '…' : n.toLocaleString('en-IN');
  }

  /** Rough scan time for a list: "about 1 min", "about 18 min". */
  duration(u: ScanUniverse): string {
    const n = this.scanner.sizeOf(u);
    return n === null ? '' : `about ${Math.max(1, Math.round(n / STOCKS_PER_MINUTE))} min`;
  }

  universeLabel(u: ScanUniverse) { return this.universeOptions.find(o => o.value === u)?.label ?? u; }

  /** Intraday calls need a trading session; out of hours only swing scans run. */
  intradayBlocked() { return !this.hours.nse().open; }

  /** The opening range is 9:15 to 9:30; a breakout needs the session open and a candle after it. */
  orbBlocked() { return this.intradayBlocked() || !openingRangeComplete(); }
  orbBlockedReason(): string {
    return this.intradayBlocked() ? 'Opening-range scans need the market open. ' + this.hours.nse().label
      : 'The opening range is 9:15 to 9:30 AM. Breakouts can be scanned from 9:35 AM.';
  }

  scan() {
    if (this.mode === 'INTRADAY' && this.intradayBlocked()) this.mode = 'SWING';
    if (this.mode === 'ORB' && this.orbBlocked()) this.mode = 'SWING';
    this.expanded = true;
    this.scanner.start(this.mode, this.universe);
  }

  inr = formatInr;

  ago(ts: number | null): string {
    if (!ts) return '';
    const min = Math.round((Date.now() - ts) / 60_000);
    if (min < 1) return 'just now';
    if (min < 60) return `${min} min ago`;
    const h = Math.round(min / 60);
    return h < 24 ? `${h} h ago` : `${Math.round(h / 24)} d ago`;
  }

  /** Date of the newest candle among the results, in India time. */
  asOfLabel(): string {
    const t = Math.max(0, ...this.scanner.hits().map(h => h.asOf));
    if (!t) return '';
    return new Date(t * 1000).toLocaleString('en-IN', { timeZone: 'Asia/Kolkata', day: 'numeric', month: 'short', hour: 'numeric', minute: '2-digit' });
  }

  modeLabel(m: string) { return m === 'SWING' ? 'Swing' : m === 'INTRADAY' ? 'Intraday' : 'Opening-range'; }

  readonly orbStatusText: Record<OrbStatus, string> = {
    HOLDING: 'Holding', BACK_IN_RANGE: 'Back in range', TARGET_HIT: 'Target 1 reached', STOPPED: 'Stopped out',
  };

  /** India time of a candle, e.g. "9:45 AM". */
  istTime(sec: number): string {
    return new Date(sec * 1000).toLocaleTimeString('en-IN', { timeZone: 'Asia/Kolkata', hour: 'numeric', minute: '2-digit' });
  }

  sigClass(s: string) { return s.includes('BUY') ? 'buy' : 'sell'; }
}
