import { Component, OnInit, OnDestroy, inject, ChangeDetectionStrategy } from '@angular/core';
import { CommonModule, DecimalPipe } from '@angular/common';
import { Router } from '@angular/router';
import { environment } from '../../../environments/environment';
import { HttpClient } from '@angular/common/http';
import { AuthService } from '../../services/auth.service';
import { AuthModalComponent } from '../auth-modal/auth-modal.component';
import { RouterLink } from '@angular/router';
import { ThemeService } from '../../services/theme.service';
import { interval, Subscription, forkJoin } from 'rxjs';
import { startWith, switchMap, catchError } from 'rxjs/operators';
import { of } from 'rxjs';

interface TickerItem { label: string; price: string; change: number; }

/** Rupees for 10 grams, before GST and making charges. */
interface GoldCard { title: string; k24: number; k22: number; k18: number; changePct: number; source?: string; sourceUrl?: string; }

/** Fewer ticker items than this are shown standing still rather than scrolling. */
const TICKER_MIN_TO_SCROLL = 3;

@Component({
    selector: 'app-landing',
    imports: [CommonModule, DecimalPipe, AuthModalComponent, RouterLink],
    templateUrl: './landing.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrls: ['./landing.component.scss']
})
export class LandingComponent implements OnInit, OnDestroy {
  auth   = inject(AuthService);
  router = inject(Router);
  private http = inject(HttpClient);
  theme  = inject(ThemeService);

  showAuth     = false;
  sessionValid = false;

  // ── Live ticker data ──────────────────────────────────────
  tickers: TickerItem[] = [];
  tickerScrolls = false;
  /** Nothing arrived within a while: say so rather than "Loading…" forever. */
  tickerGaveUp = false;
  private giveUpTimer = setTimeout(() => this.tickerGaveUp = true, 15_000);
  /** The BTC price request failed and no earlier price is on screen. */
  btcUnavailable = false;

  // ── BTC / Crypto ─────────────────────────────────────────
  btcPrice  = 0; btcChange = 0; btcHigh = 0; btcLow = 0; btcAtr = 0;
  /** 0 until a real USD/INR rate arrives: no made-up rate is shown or used for rupee figures. */
  usdInr    = 0;

  get btcInr()   { return this.btcPrice * this.usdInr; }
  get btcSL()    { return this.btcPrice - this.btcAtr * 1.5; }
  get btcT1()    { return this.btcPrice + this.btcAtr * 1.5 * 1.5; }
  get btcT2()    { return this.btcPrice + this.btcAtr * 1.5 * 3; }
  get btcT3()    { return this.btcPrice + this.btcAtr * 1.5 * 5; }
  get btcSLInr() { return this.btcSL  * this.usdInr; }
  get btcT1Inr() { return this.btcT1  * this.usdInr; }
  get btcT2Inr() { return this.btcT2  * this.usdInr; }
  get btcT3Inr() { return this.btcT3  * this.usdInr; }

  // ── Market sentiment ─────────────────────────────────────
  niftyChange  = 0;
  sensexChange = 0;
  btcSentiment = 0;   // BTC 24h change
  fearGreedValue = 50;          // neutral input to the mood score until a real reading arrives
  fearGreedLabel = 'Neutral';
  /** True once a real Fear & Greed reading came in; until then none is shown. */
  fearGreedLive  = false;

  /** At least one real input to the mood score has arrived. */
  get hasMarketData(): boolean { return this.niftyPrice > 0 || this.btcPrice > 0 || this.fearGreedLive; }

  get overallSentiment(): 'STRONGLY_BULLISH'|'BULLISH'|'NEUTRAL'|'BEARISH'|'STRONGLY_BEARISH' {
    // Weighted: Nifty 40%, Sensex 30%, BTC 20%, Fear&Greed 10%
    const score = (this.niftyChange * 0.4) + (this.sensexChange * 0.3) +
                  (this.btcSentiment * 0.2) + ((this.fearGreedValue - 50) / 10 * 0.1);
    if (score >  1.5) return 'STRONGLY_BULLISH';
    if (score >  0.4) return 'BULLISH';
    if (score < -1.5) return 'STRONGLY_BEARISH';
    if (score < -0.4) return 'BEARISH';
    return 'NEUTRAL';
  }
  get sentimentLabel(): string {
    const m: Record<string,string> = {
      'STRONGLY_BULLISH':'Strongly Bullish 🚀','BULLISH':'Bullish 📈',
      'NEUTRAL':'Neutral ⚖️','BEARISH':'Bearish 📉','STRONGLY_BEARISH':'Strongly Bearish 🔴'
    };
    return m[this.overallSentiment] || 'Loading…';
  }
  get sentimentColor(): string {
    const s = this.overallSentiment;
    if (s==='STRONGLY_BULLISH') return 'var(--tv-green)';
    if (s==='BULLISH')          return 'var(--tv-cyan)';
    if (s==='BEARISH')          return 'var(--tv-red)';
    if (s==='STRONGLY_BEARISH') return '#FF0040';
    return 'var(--tv-gold)';
  }

  // ── Gold prices (INR) ─────────────────────────────────────
  goldUsd    = 0;   // per troy oz
  goldChange = 0;
  /** India's published rate; null while loading (goldAsked false) or when the server has none. */
  private published: any = null;
  private goldAsked = false;

  /** The published rate, or else an estimate from the world price: 31.1035 g to the ounce, plus India's 15% import duty. */
  get gold(): GoldCard | null {
    const p = this.published;
    if (p) {
      const today = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Kolkata' }).format(new Date());
      const day = new Date(p.date + 'T00:00:00Z').toLocaleDateString('en-IN', { day: 'numeric', month: 'short', timeZone: 'UTC' });
      return { ...p, title: p.date === today ? 'Gold today' : `Gold, ${day}` };
    }
    if (!this.goldAsked || !this.goldUsd || !this.usdInr) return null;
    const k24 = (this.goldUsd / 31.1035) * 10 * this.usdInr * 1.15;
    return { title: 'Gold, estimate', k24, k22: k24 * 22/24, k18: k24 * 18/24, changePct: this.goldChange };
  }

  // ── Nifty / Sensex ────────────────────────────────────────
  niftyPrice  = 0;
  sensexPrice = 0;

  private subs: Subscription[] = [];

  // ── Formatters ────────────────────────────────────────────
  fmtL(inr: number): string {
    if (!inr) return '—';
    return `₹${(inr/100000).toFixed(2)}L`;
  }
  fmtInr(inr: number): string {
    if (!inr) return '₹—';
    return `₹${Math.round(inr).toLocaleString('en-IN')}`;
  }
  fmtK(n: number): string {
    if (!n) return '—';
    return n >= 1000 ? `${(n/1000).toFixed(2)}K` : n.toFixed(2);
  }
  fmtGold(n: number): string {
    if (!n) return '—';
    return `₹${Math.round(n).toLocaleString('en-IN')}`;
  }
  pctClass(v: number): string { return v >= 0 ? 'up' : 'dn'; }
  pctStr(v: number):   string { return (v >= 0 ? '+' : '') + v.toFixed(2) + '%'; }

  ngOnInit() {
    // This is the public landing page, not behind authGuard, so it must await
    // sessionReady before checking isLoggedIn — otherwise a logged-in user could
    // briefly see isLoggedIn: false while session restoration is still resolving.
    this.auth.sessionReady.then(() => {
      if (this.auth.isLoggedIn) {
        this.auth.refreshProfile().subscribe({
          next:  r => { this.sessionValid = !!r?.success; },
          error: () => { this.sessionValid = false; }
        });
      }
    });
    this.startAllFeeds();
  }

  ngOnDestroy() { clearTimeout(this.giveUpTimer); this.subs.forEach(s => s.unsubscribe()); }

  private startAllFeeds() {
    // ── BTC every 15s ────────────────────────────────────────
    this.subs.push(
      interval(15000).pipe(
        startWith(0),
        switchMap(() => this.http.get<any>(
          `${environment.binanceUrl}/api/v3/ticker/24hr?symbol=BTCUSDT`
        ).pipe(catchError(() => of(null))))
      ).subscribe(d => {
        if (!d) { this.btcUnavailable = this.btcPrice === 0; return; }
        this.btcUnavailable = false;
        this.btcPrice    = parseFloat(d.lastPrice);
        this.btcChange   = parseFloat(d.priceChangePercent);
        this.btcHigh     = parseFloat(d.highPrice);
        this.btcLow      = parseFloat(d.lowPrice);
        this.btcAtr      = (this.btcHigh - this.btcLow) / 4;
        this.btcSentiment = this.btcChange;
        this.updateTickers();
      })
    );

    // ── Nifty + Sensex every 60s via Yahoo Finance proxy ─────
    this.subs.push(
      interval(60000).pipe(
        startWith(0),
        switchMap(() => forkJoin({
          nifty:  this.http.get<any>(`${environment.yahooUrl}/v8/finance/chart/%5ENSEI?range=1d&interval=1d`).pipe(catchError(() => of(null))),
          sensex: this.http.get<any>(`${environment.yahooUrl}/v8/finance/chart/%5EBSESN?range=1d&interval=1d`).pipe(catchError(() => of(null))),
        }))
      ).subscribe(({ nifty, sensex }) => {
        if (nifty?.chart?.result?.[0]) {
          const r = nifty.chart.result[0].meta;
          this.niftyPrice  = r.regularMarketPrice || 0;
          this.niftyChange = r.regularMarketChangePercent || 0;
        }
        if (sensex?.chart?.result?.[0]) {
          const r = sensex.chart.result[0].meta;
          this.sensexPrice  = r.regularMarketPrice || 0;
          this.sensexChange = r.regularMarketChangePercent || 0;
        }
        this.updateTickers();
      })
    );

    // ── India's published gold rate every 30 min ──
    this.subs.push(
      interval(1_800_000).pipe(
        startWith(0),
        switchMap(() => this.http.get<any>(`${environment.apiUrl}/gold-rate`).pipe(catchError(() => of(null))))
      ).subscribe(r => { this.published = r?.data ?? this.published; this.goldAsked = true; })
    );

    // ── World gold price (Yahoo Finance) every 60s ──
    this.subs.push(
      interval(60000).pipe(
        startWith(0),
        switchMap(() => this.http.get<any>(
          `${environment.yahooUrl}/v8/finance/chart/GC%3DF?range=1d&interval=1d`
        ).pipe(catchError(() => of(null))))
      ).subscribe(d => {
        if (d?.chart?.result?.[0]) {
          const meta = d.chart.result[0].meta;
          this.goldUsd    = meta.regularMarketPrice || 0;
          this.goldChange = meta.regularMarketChangePercent || 0;
          this.updateTickers();
        }
      })
    );

    // ── USD/INR + key forex every 60s ────────────────────────
    this.subs.push(
      interval(60000).pipe(
        startWith(0),
        switchMap(() => this.http.get<any>(
          `${environment.forexUrl}/latest?from=USD&to=INR`
        ).pipe(catchError(() => of(null))))
      ).subscribe(r => {
        if (r?.rates?.INR) { this.usdInr = r.rates.INR; this.updateTickers(); }
      })
    );

    // ── Fear & Greed index every 5 min ───────────────────────
    this.subs.push(
      interval(300000).pipe(
        startWith(0),
        switchMap(() => this.http.get<any>('/fng-api/fng/?limit=30&format=json').pipe(catchError(() => of(null))))
      ).subscribe(d => {
        const val = parseInt(d?.data?.[0]?.value, 10);
        if (!isFinite(val)) return;   // keep the last real reading, or none
        this.fearGreedValue = val;
        this.fearGreedLabel = d?.data?.[0]?.value_classification || '';
        this.fearGreedLive  = true;
      })
    );
  }

  private updateTickers() {
    const items: TickerItem[] = [];
    if (this.niftyPrice)  items.push({ label:'NIFTY50',  price: this.fmtK(this.niftyPrice),  change: this.niftyChange });
    if (this.sensexPrice) items.push({ label:'SENSEX',   price: this.fmtK(this.sensexPrice), change: this.sensexChange });
    if (this.btcPrice)    items.push({ label:'BTC/USDT', price: `$${Math.round(this.btcPrice).toLocaleString()}`, change: this.btcChange });
    if (this.usdInr)      items.push({ label:'USD/INR',  price: this.usdInr.toFixed(2), change: 0 });
    if (this.goldUsd)     items.push({ label:'GOLD/oz',  price: `$${Math.round(this.goldUsd).toLocaleString()}`, change: this.goldChange });
    // Scrolling needs a second copy to loop seamlessly, but with only a couple of
    // items both copies are on screen at once and read as a repeated value.
    this.tickerScrolls = items.length >= TICKER_MIN_TO_SCROLL;
    this.tickers = this.tickerScrolls ? [...items, ...items] : items;
  }

  openAuth() {
    if (this.sessionValid) { this.router.navigate(['/app']); return; }
    this.showAuth = true;
  }
  goToDashboard() { this.router.navigate(['/app']); }
  onLoggedIn()    { this.showAuth = false; this.router.navigate(['/app']); }
}
