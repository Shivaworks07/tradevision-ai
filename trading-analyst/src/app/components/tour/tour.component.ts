import { Component, ChangeDetectionStrategy, HostListener, output, signal } from '@angular/core';

export const TOUR_DONE_KEY = 'tv_tour_done';

export interface TourStep { icon: string; title: string; text: string; }

export const TOUR_STEPS: TourStep[] = [
  { icon: '👋', title: 'Welcome to TradeVision 360',
    text: 'Trade calls for NSE stocks and crypto: whether to buy or sell, where to enter, where to cut the loss and where to take profit.' },
  { icon: '🔍', title: 'Find anything',
    text: 'Search any NSE stock or coin from the top bar (press / on a keyboard, or tap 🔍 on a phone). It opens the live chart and the call.' },
  { icon: '📊', title: 'Read a call',
    text: 'Tap Analyze on a stock or coin. "In plain words" explains why, and you can share the call as a picture. Calls are a second opinion, not advice.' },
  { icon: '🔔', title: 'Get alerts',
    text: 'Set a price level on Alerts and turn on alerts for this device: they arrive even with the app closed. ⭐ a stock or coin to hear when its call changes.' },
  { icon: '📱', title: 'Use it like an app',
    text: 'Install TradeVision 360 from the Alerts screen (or the browser menu). It opens where you left off: same screen, coin and timeframe.' },
];

/** A short first-time walk-through; reopened from "Quick tour" in the menu. */
@Component({
  selector: 'app-tour',
  templateUrl: './tour.component.html',
  styleUrls: ['./tour.component.scss'],
  changeDetection: ChangeDetectionStrategy.Eager,
})
export class TourComponent {
  readonly steps = TOUR_STEPS;
  readonly i = signal(0);
  readonly closed = output<void>();

  get step(): TourStep { return this.steps[this.i()]; }
  get last(): boolean { return this.i() === this.steps.length - 1; }

  next() { if (this.last) this.done(); else this.i.update(v => v + 1); }
  back() { this.i.update(v => Math.max(0, v - 1)); }

  done() {
    try { localStorage.setItem(TOUR_DONE_KEY, '1'); } catch {}
    this.closed.emit();
  }

  @HostListener('document:keydown', ['$event'])
  onKey(e: KeyboardEvent) {
    if (e.key === 'Escape') this.done();
    else if (e.key === 'ArrowRight') this.next();
    else if (e.key === 'ArrowLeft') this.back();
  }

  static shouldShow(): boolean {
    try { return !localStorage.getItem(TOUR_DONE_KEY); } catch { return false; }
  }
}
