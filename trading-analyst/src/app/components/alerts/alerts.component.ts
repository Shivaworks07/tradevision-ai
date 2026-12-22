import { Component, ChangeDetectionStrategy, OnInit, inject } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router, RouterModule } from '@angular/router';
import { PriceAlertService, PriceAlert, AlertMarket, AlertCondition, formatAlertPrice } from '../../services/price-alert.service';
import { PwaService } from '../../services/pwa.service';

/** Price alerts the user sets, and alerts on this phone or computer while the app is closed. */
@Component({
  selector: 'app-alerts',
  imports: [FormsModule, RouterModule],
  templateUrl: './alerts.component.html',
  styleUrls: ['./alerts.component.scss'],
  changeDetection: ChangeDetectionStrategy.Eager,
})
export class AlertsComponent implements OnInit {
  readonly svc = inject(PriceAlertService);
  readonly pwa = inject(PwaService);
  private route = inject(ActivatedRoute);
  private router = inject(Router);

  market: AlertMarket = 'CRYPTO';
  symbol = '';
  name = '';
  condition: AlertCondition = 'ABOVE';
  price: number | null = null;
  note = '';
  /** The price the user was looking at, when they came from a chart or a call. */
  refPrice: number | null = null;

  saving = false;
  loading = true;
  error = '';
  saved = '';
  pushMsg = '';
  pushBusy = false;

  ngOnInit() {
    const q = this.route.snapshot.queryParamMap;
    const m = (q.get('market') || '').toUpperCase();
    if (m === 'STOCK' || m === 'CRYPTO') this.market = m;
    this.symbol = (q.get('symbol') || '').toUpperCase().replace(/\.NS$/, '').replace(/\/?USDT$/, '').slice(0, 20);
    this.name = (q.get('name') || '').slice(0, 60);
    const p = Number(q.get('price'));
    if (isFinite(p) && p > 0) { this.refPrice = p; this.price = roundNice(p * 1.02); }
    this.svc.list().subscribe({ next: () => this.loading = false, error: () => this.loading = false });
    this.pwa.refreshPushState();
  }

  get active(): PriceAlert[] { return this.svc.alerts().filter(a => a.active); }
  get fired(): PriceAlert[] { return this.svc.alerts().filter(a => !a.active).slice(0, 20); }

  /** +2% / -2% from where the price was when the user came here. */
  nudge(pct: number) {
    if (!this.refPrice) return;
    this.price = roundNice(this.refPrice * (1 + pct / 100));
    this.condition = pct >= 0 ? 'ABOVE' : 'BELOW';
  }

  save() {
    this.error = ''; this.saved = '';
    const symbol = this.symbol.trim().toUpperCase();
    if (!symbol) { this.error = this.market === 'CRYPTO' ? 'Enter a coin, like BTC.' : 'Enter an NSE symbol, like RELIANCE.'; return; }
    if (!this.price || this.price <= 0) { this.error = 'Enter a price above zero.'; return; }
    this.saving = true;
    this.svc.create({ market: this.market, symbol, name: this.name || undefined, condition: this.condition, price: +this.price, note: this.note || undefined })
      .subscribe({
        next: a => {
          this.saving = false;
          this.saved = `Alert set: ${a.name} ${a.condition === 'ABOVE' ? 'above' : 'below'} ${this.money(a.market, a.price)}.`
            + (this.pwa.pushState() === 'on' ? '' : ' Turn on phone alerts above to get it while the app is closed.');
          this.note = '';
          if (this.route.snapshot.queryParamMap.keys.length) this.router.navigate([], { queryParams: {}, replaceUrl: true });
        },
        error: e => { this.saving = false; this.error = e?.error?.message || "Couldn't set the alert. Try again."; },
      });
  }

  remove(a: PriceAlert) {
    this.svc.delete(a.id).subscribe({ error: () => this.error = "Couldn't delete the alert. Try again." });
  }

  /** Set a fired alert again with the same level. */
  again(a: PriceAlert) {
    this.market = a.market;
    this.symbol = a.market === 'CRYPTO' ? a.symbol.replace(/USDT$/, '') : a.symbol;
    this.name = a.name;
    this.condition = a.condition === 'ABOVE' ? 'BELOW' : 'ABOVE';
    this.price = a.price;
    this.refPrice = a.triggeredPrice ?? null;
    window.scrollTo({ top: 0, behavior: 'smooth' });
  }

  open(a: PriceAlert) {
    if (a.market === 'CRYPTO') this.router.navigate(['/app/crypto'], { queryParams: { coin: a.symbol.replace(/USDT$/, '') } });
    else this.router.navigate(['/app/stocks'], { queryParams: { open: a.symbol } });
  }

  /** How far the price must move from when the alert was set. */
  distance(a: PriceAlert): string {
    if (!a.priceAtCreate) return '';
    const pct = (a.price - a.priceAtCreate) / a.priceAtCreate * 100;
    return `${pct >= 0 ? '+' : ''}${pct.toFixed(pct > -1 && pct < 1 ? 2 : 1)}% from ${this.money(a.market, a.priceAtCreate)}`;
  }

  money(m: AlertMarket | string, v: number) { return formatAlertPrice(m, v); }

  when(iso?: string | null): string {
    if (!iso) return '';
    return new Date(iso).toLocaleString('en-IN', { day: 'numeric', month: 'short', hour: 'numeric', minute: '2-digit', hour12: true, timeZone: 'Asia/Kolkata' });
  }

  async enablePush() { this.pushBusy = true; this.pushMsg = await this.pwa.enablePush(); this.pushBusy = false; }
  async disablePush() { this.pushBusy = true; this.pushMsg = await this.pwa.disablePush(); this.pushBusy = false; }
  async testPush() { this.pushBusy = true; this.pushMsg = await this.pwa.sendTest(); this.pushBusy = false; }
  async install() { await this.pwa.install(); }
}

/** A level with as many decimals as the price deserves: 1,234.5 → 1,235; 0.51234 → 0.5123. */
export function roundNice(v: number): number {
  const d = v >= 1000 ? 0 : v >= 100 ? 1 : v >= 1 ? 2 : v >= 0.01 ? 4 : 8;
  return +v.toFixed(d);
}
