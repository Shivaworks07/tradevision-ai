import { Component, inject, OnInit, OnDestroy, ChangeDetectionStrategy, HostListener } from '@angular/core';

import { RouterModule, Router, NavigationEnd } from '@angular/router';
import { filter } from 'rxjs/operators';
import { AuthService } from '../../services/auth.service';
import { CurrencyService } from '../../services/currency.service';
import { IconComponent } from '../../shared/icon.component';
import { FeedbackComponent } from '../feedback/feedback.component';
import { NotificationService, NotificationPrefs } from '../../services/notification.service';
import { SignalAlertService } from '../../services/signal-alert.service';
import { SquareOffReminderService } from '../../services/square-off-reminder.service';
import { ThemeService } from '../../services/theme.service';

@Component({
    selector: 'app-shell',
    imports: [RouterModule, IconComponent, FeedbackComponent],
    templateUrl: './app-shell.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrls: ['./app-shell.component.scss']
})
export class AppShellComponent implements OnInit, OnDestroy {
  auth     = inject(AuthService);
  currency = inject(CurrencyService);
  router   = inject(Router);
  notif    = inject(NotificationService);
  theme    = inject(ThemeService);
  private signalAlerts = inject(SignalAlertService);
  private squareOff    = inject(SquareOffReminderService);
  get notifPrefs() { return this.notif.prefs(); }

  togglePrefArr(key: 'directions'|'markets'|'signalTypes', value: string) {
    const arr = [...(this.notif.prefs()[key] as string[])];
    const idx = arr.indexOf(value);
    if (idx >= 0) { if (arr.length > 1) arr.splice(idx, 1); }
    else arr.push(value);
    this.notif.savePrefs({ [key]: arr } as any);
  }
  updatePref(key: keyof NotificationPrefs, value: any) {
    this.notif.savePrefs({ [key]: value });
  }

  showNotifPanel = false;
  notifTab: 'alerts'|'prefs' = 'alerts';
  get isAdmin(): boolean {
    const u = this.auth.currentUser();
    return (u as any)?.role === 'ADMIN';
  }

  enableNotifications() {
    this.notif.requestPermission().then(ok => {
      if (ok) this.showNotifPanel = false;
    });
  }
  toggleNotifPanel() { this.showNotifPanel = !this.showNotifPanel; }

  /** Closes the alert panel on a click outside it, or on Escape. */
  @HostListener('document:click', ['$event'])
  onDocClick(e: MouseEvent) {
    if (!this.showNotifPanel) return;
    const t = e.target as Element | null;
    // A click that re-rendered its own button (e.g. a tab) has left the page by now: keep the panel.
    if (t && t.isConnected && !t.closest('.notif-wrap')) this.showNotifPanel = false;
  }
  @HostListener('document:keydown.escape')
  onEscape() { this.showNotifPanel = false; }

  alertAgo(ts: number): string {
    const m = Math.max(0, Math.floor((Date.now() - ts) / 60_000));
    if (m < 1) return 'just now';
    if (m < 60) return `${m} min ago`;
    const h = Math.floor(m / 60);
    return h < 24 ? `${h} h ago` : new Date(ts).toLocaleString('en-IN', { day: 'numeric', month: 'short', hour: 'numeric', minute: '2-digit', hour12: true, timeZone: 'Asia/Kolkata' });
  }
  get alertHistory() { return this.notif.getHistory().slice(0, 10); }
  get watch() { return this.signalAlerts.status; }
  watchSummary(): string {
    const { coins, stocks } = this.watch();
    const part = (n: number, one: string, many: string) => n ? `${n} ${n === 1 ? one : many}` : '';
    return [part(coins, 'coin', 'coins'), part(stocks, 'stock', 'stocks')].filter(Boolean).join(' and ');
  }
  clearAlerts() { this.notif.clearHistory(); }

  currentRoute = '/app/stocks';
  menuOpen     = false;

  /** Shown in the top bar on wide screens. Kept short so it fits a 1280px laptop. */
  readonly navItems = [
    { label: 'Stocks',     icon: 'stocks',   route: '/app/stocks'    },
    { label: 'Crypto',     icon: 'crypto',   route: '/app/crypto'    },
    // Forex is hidden for now. The page and its /app/forex route still exist; uncomment to bring the tab back.
    // { label: 'Forex',      icon: 'globe',    route: '/app/forex'     },
    { label: 'IPO',        icon: 'ipo',      route: '/app/ipo'       },
    { label: 'Backtest',   icon: 'backtest', route: '/app/backtest'  },
    { label: 'Watchlist',  icon: 'heart',    route: '/app/watchlist' },
    { label: 'Positions',  icon: 'target',   route: '/app/positions' },
  ];

  /** Behind "More" in the top bar; listed in full in the drawer. */
  readonly moreItems = [
    { label: 'Analytics',      icon: 'brain',      route: '/app/analytics' },
    { label: 'Replay',         icon: 'history',    route: '/app/replay' },
    { label: 'Track Record',   icon: 'star',       route: '/app/accuracy' },
    { label: 'News',           icon: 'info',       route: '/app/news' },
    { label: 'Strategy Plans', icon: 'chart-line', route: '/app/strategy-plans' },
    { label: 'Stock bot',      icon: 'stocks',     route: '/app/stock-bot' },
    { label: 'Bot connection', icon: 'shield',     route: '/app/broker' },
    { label: 'Settings',       icon: 'settings',   route: '/app/settings' },
  ];

  moreOpen = false;
  get moreActive(): boolean { return this.moreItems.some(i => this.isActive(i.route)); }

  ngOnInit() {
    if (!this.auth.isLoggedIn) { this.router.navigate(['/']); return; }
    // Once the profile is in, so the first check already knows the watchlist.
    this.auth.refreshProfile().subscribe(() => this.signalAlerts.start(() => this.router.url.startsWith('/app/crypto')));
    this.squareOff.start();
    this.router.events
      .pipe(filter(e => e instanceof NavigationEnd))
      .subscribe((e: any) => { this.currentRoute = e.urlAfterRedirects; this.menuOpen = false; this.moreOpen = false; });
    this.currentRoute = this.router.url;
  }

  ngOnDestroy() { this.signalAlerts.stop(); this.squareOff.stop(); }

  navigate(route: string) { this.moreOpen = false; this.router.navigate([route]); }
  isActive(r: string) { return this.currentRoute.startsWith(r); }
  logout() { this.auth.logout(); this.router.navigate(['/']); }
}
