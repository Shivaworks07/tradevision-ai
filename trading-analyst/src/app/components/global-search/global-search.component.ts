import { Component, ChangeDetectionStrategy, ElementRef, HostListener, OnDestroy, OnInit, ViewChild, inject, input, output } from '@angular/core';
import { Router } from '@angular/router';
import { Subject, Subscription, of } from 'rxjs';
import { catchError, debounceTime, distinctUntilChanged, switchMap } from 'rxjs/operators';
import { LiveDataService } from '../../services/live-data.service';

export interface SearchHit {
  kind: 'coin' | 'stock' | 'page';
  label: string;
  sub: string;
  /** Where it goes: a route and query params. */
  route: string;
  params?: Record<string, string>;
}

export interface SearchPage { label: string; route: string; }

/**
 * One search box for the whole app: NSE stocks, coins and screens. "/" focuses it from any
 * screen. Picking a stock opens its chart and call on Stocks; a coin opens its chart on Crypto.
 */
@Component({
  selector: 'app-global-search',
  templateUrl: './global-search.component.html',
  styleUrls: ['./global-search.component.scss'],
  changeDetection: ChangeDetectionStrategy.Eager,
})
export class GlobalSearchComponent implements OnInit, OnDestroy {
  private live = inject(LiveDataService);
  private router = inject(Router);
  private host = inject<ElementRef<HTMLElement>>(ElementRef);

  /** Screens that can be searched by name. */
  readonly pages = input<SearchPage[]>([]);
  /** Fired after a pick, so a phone overlay can close. */
  readonly picked = output<void>();

  @ViewChild('box', { static: true }) box!: ElementRef<HTMLInputElement>;

  query = '';
  open = false;
  active = 0;
  coins: SearchHit[] = [];
  stocks: SearchHit[] = [];
  pageHits: SearchHit[] = [];
  loadingStocks = false;
  private q$ = new Subject<string>();
  private sub?: Subscription;

  /** Screens first, then an exact symbol ("sol" → SOL), then the rest: stocks before coins. */
  get hits(): SearchHit[] {
    const q = this.query.trim().toUpperCase();
    const all = [...this.stocks, ...this.coins];
    return [...this.pageHits, ...all.filter(h => h.label === q), ...all.filter(h => h.label !== q)];
  }

  ngOnInit() {
    this.sub = this.q$.pipe(
      debounceTime(250), distinctUntilChanged(),
      switchMap(q => {
        if (q.length < 2) { this.loadingStocks = false; return of([]); }
        this.loadingStocks = true;
        return this.live.searchNSEStocksLive(q).pipe(catchError(() => of([])));
      }),
    ).subscribe(rows => {
      this.loadingStocks = false;
      this.stocks = rows.slice(0, 7).map(r => {
        const sym = r.sym.replace(/\.NS$/, '');
        return { kind: 'stock' as const, label: sym, sub: `${r.name}${r.exchange ? ' · ' + r.exchange : ' · NSE'}`,
          route: '/app/stocks', params: { open: sym, name: r.name } };
      });
      this.clampActive();
    });
  }

  ngOnDestroy() { this.sub?.unsubscribe(); }

  focus() { this.box.nativeElement.focus(); }

  onInput() {
    const q = this.query.trim();
    this.open = q.length > 0;
    this.active = 0;
    const lq = q.toLowerCase();
    this.coins = !q ? [] : this.live.searchCryptoCoins(q)
      // Exact symbol first: "S" should find Sonic before every coin with an S in its name.
      .sort((a, b) => Number(b.symbol.toLowerCase() === lq) - Number(a.symbol.toLowerCase() === lq))
      .slice(0, 5)
      .map(c => ({ kind: 'coin' as const, label: c.symbol, sub: `${c.name} · Crypto`, route: '/app/crypto', params: { coin: c.symbol } }));
    this.pageHits = !q ? [] : this.pages().filter(p => p.label.toLowerCase().includes(lq)).slice(0, 3)
      .map(p => ({ kind: 'page' as const, label: p.label, sub: 'Screen', route: p.route }));
    if (q.length < 2) this.stocks = [];
    this.q$.next(q);
  }

  onKey(e: KeyboardEvent) {
    const n = this.hits.length;
    if (e.key === 'ArrowDown') { e.preventDefault(); if (n) this.active = (this.active + 1) % n; }
    else if (e.key === 'ArrowUp') { e.preventDefault(); if (n) this.active = (this.active - 1 + n) % n; }
    else if (e.key === 'Enter') { e.preventDefault(); const h = this.hits[this.active]; if (h) this.pick(h); }
    else if (e.key === 'Escape') { this.close(); this.box.nativeElement.blur(); }
  }

  pick(h: SearchHit) {
    this.router.navigate([h.route], { queryParams: h.params ?? {} });
    this.query = '';
    this.close();
    this.box.nativeElement.blur();
    this.picked.emit();
  }

  close() { this.open = false; this.coins = []; this.stocks = []; this.pageHits = []; }

  private clampActive() { if (this.active >= this.hits.length) this.active = 0; }

  /** "/" from anywhere (not while typing in a field) jumps to the search box. */
  @HostListener('document:keydown', ['$event'])
  onDocKey(e: KeyboardEvent) {
    if (e.key !== '/' || e.ctrlKey || e.metaKey || e.altKey) return;
    const t = e.target as HTMLElement | null;
    if (t && (t.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(t.tagName))) return;
    if (!this.host.nativeElement.offsetParent) return; // hidden copy (phone/desktop)
    e.preventDefault();
    this.focus();
  }

  @HostListener('document:click', ['$event'])
  onDocClick(e: MouseEvent) {
    const t = e.target as Node | null;
    if (this.open && t && !this.host.nativeElement.contains(t)) this.close();
  }
}
