import { Routes } from '@angular/router';
import { authGuard } from './guards/auth.guard';
import { adminGuard } from './guards/admin.guard';
import { lastRoute } from './shared/last-route';

export const routes: Routes = [
  {
    path: '',
    title: 'TradeVision 360 — AI Trade Calls for Indian Stocks & Crypto',
    loadComponent: () => import('./components/landing/landing.component').then(m => m.LandingComponent)
  },
  {
    path: 'app',
    // canActivate runs before navigation completes, so the authenticated shell and
    // everything it lazy-loads as children never starts initializing until authGuard has
    // confirmed isLoggedIn. The backend remains the actual security boundary regardless;
    // this guard is purely about not showing authenticated UI prematurely.
    canActivate: [authGuard],
    loadComponent: () => import('./components/app-shell/app-shell.component').then(m => m.AppShellComponent),
    children: [
      // Opens the screen used last time (Stocks the first time).
      { path: '', redirectTo: () => lastRoute(), pathMatch: 'full' },
      { path: 'stocks',   title: 'Indian Stocks — TradeVision 360', loadComponent: () => import('./components/indian-market/indian-market.component').then(m => m.IndianMarketComponent) },
      { path: 'forex',    title: 'Forex — TradeVision 360', loadComponent: () => import('./components/forex/forex.component').then(m => m.ForexComponent) },
      { path: 'crypto',   title: 'Crypto — TradeVision 360', loadComponent: () => import('./components/crypto-terminal/crypto-terminal.component').then(m => m.CryptoTerminalComponent) },
      { path: 'ipo',      title: 'IPO Tracker — TradeVision 360', loadComponent: () => import('./components/ipo/ipo.component').then(m => m.IpoComponent) },
      { path: 'backtest',  title: 'Backtest — TradeVision 360', loadComponent: () => import('./components/backtest/backtest.component').then(m => m.BacktestComponent) },
      { path: 'analytics', title: 'Analytics — TradeVision 360', loadComponent: () => import('./components/analytics/analytics.component').then(m => m.AnalyticsComponent) },
      { path: 'replay',    title: 'Replay — TradeVision 360', loadComponent: () => import('./components/replay/replay.component').then(m => m.ReplayComponent) },
      { path: 'accuracy',  title: 'Track Record — TradeVision 360', loadComponent: () => import('./components/accuracy/accuracy.component').then(m => m.AccuracyComponent) },
      { path: 'watchlist', title: 'Watchlist — TradeVision 360', loadComponent: () => import('./components/watchlist/watchlist.component').then(m => m.WatchlistComponent) },
      { path: 'admin',     redirectTo: '/admin' },
      { path: 'settings',  title: 'Settings — TradeVision 360', loadComponent: () => import('./components/settings/settings.component').then(m => m.SettingsComponent) },
      { path: 'stock-bot', title: 'Stock Bot — TradeVision 360', loadComponent: () => import('./components/stock-bot/stock-bot.component').then(m => m.StockBotComponent) },
      { path: 'broker',    title: 'Bot Connection — TradeVision 360', loadComponent: () => import('./components/broker-settings/broker-settings.component').then(m => m.BrokerSettingsComponent) },
      // Multi-strategy-plan management UI, full context in the backend's StrategyPlan class
      // javadoc. Reachable at /app/strategy-plans.
      { path: 'strategy-plans', title: 'Strategy Plans — TradeVision 360', loadComponent: () => import('./components/strategy-plans/strategy-plans.component').then(m => m.StrategyPlansComponent) },
      // Position/execution dashboard. Reachable at /app/positions.
      { path: 'positions', title: 'Positions — TradeVision 360', loadComponent: () => import('./components/positions/positions.component').then(m => m.PositionsComponent) },
      { path: 'alerts',    title: 'Alerts — TradeVision 360', loadComponent: () => import('./components/alerts/alerts.component').then(m => m.AlertsComponent) },
      { path: 'news',      title: 'News — TradeVision 360', loadComponent: () => import('./components/newsroom/newsroom.component').then(m => m.NewsroomComponent) },
    ]
  },
  { path: 'admin-login', title: 'Admin sign-in — TradeVision 360', loadComponent: () => import('./components/admin-login/admin-login.component').then(m => m.AdminLoginComponent) },
  { path: 'admin', canActivate: [adminGuard], title: 'Admin — TradeVision 360', loadComponent: () => import('./components/admin-panel/admin-panel.component').then(m => m.AdminPanelComponent) },
  { path: 'terms',   title: 'Terms of Use — TradeVision 360', data: { page: 'terms' },   loadComponent: () => import('./components/legal/legal.component').then(m => m.LegalComponent) },
  { path: 'privacy', title: 'Privacy Policy — TradeVision 360', data: { page: 'privacy' }, loadComponent: () => import('./components/legal/legal.component').then(m => m.LegalComponent) },
  { path: '**', redirectTo: '' }
];
