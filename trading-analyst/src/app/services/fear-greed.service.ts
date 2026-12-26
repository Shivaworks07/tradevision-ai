import { Injectable, inject } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, of, map, catchError, shareReplay, timer, switchMap } from 'rxjs';

export interface FearGreedData {
  value:          number;       // 0-100
  classification: string;       // Extreme Fear / Fear / Neutral / Greed / Extreme Greed
  timestamp:      number;
  // Historical
  yesterday:      number;
  lastWeek:       number;
  lastMonth:      number;
  /** The mood in plain words. */
  meaning:        string;
  color:          string;
  emoji:          string;
  // Chart data
  history:        { value: number; classification: string; timestamp: number }[];
  /**
   * false means the real data source failed or returned nothing — every other field here is a
   * placeholder, NOT a real reading. A trading-facing UI must not render this as if it were a
   * genuine "Neutral 50" sentiment reading; consumers must check this before displaying or
   * using any of the other fields.
   */
  available:      boolean;
}

@Injectable({ providedIn: 'root' })
export class FearGreedService {
  private http = inject(HttpClient);

  private cache$: Observable<FearGreedData> | null = null;

  get(): Observable<FearGreedData> {
    if (!this.cache$) {
      this.cache$ = this.http.get<any>('/fng-api/fng/?limit=30&format=json').pipe(
        map(r => this.process(r)),
        catchError(() => of(this.unavailableData())),
        shareReplay(1)
      );
      // Refresh every 30 minutes
      timer(30 * 60 * 1000).subscribe(() => this.cache$ = null);
    }
    return this.cache$;
  }

  private process(raw: any): FearGreedData {
    const data = raw?.data || [];
    if (!data.length) return this.unavailableData();

    const current   = data[0];
    const yesterday = data[1] || current;
    const lastWeek  = data[7] || data[data.length-1] || current;
    const lastMonth = data[29] || data[data.length-1] || current;

    const val = parseInt(current.value);

    return {
      value:          val,
      classification: current.value_classification,
      timestamp:      parseInt(current.timestamp) * 1000,
      yesterday:      parseInt(yesterday.value),
      lastWeek:       parseInt(lastWeek.value),
      lastMonth:      parseInt(lastMonth.value),
      meaning:        this.meaning(val),
      color:          this.getColor(val),
      emoji:          this.getEmoji(val),
      history: data.slice(0, 30).map((d: any) => ({
        value:          parseInt(d.value),
        classification: d.value_classification,
        timestamp:      parseInt(d.timestamp) * 1000
      })),
      available: true
    };
  }

  /** What the reading says about the market's mood. Never advice to buy or sell: the app has not tested the index as a rule. */
  private meaning(val: number): string {
    if (val <= 20) return 'People are very worried. Prices can keep falling for weeks at levels like this.';
    if (val <= 40) return 'People are worried, and many are selling or waiting.';
    if (val <= 60) return 'The mood is balanced, with no strong lean either way.';
    if (val <= 80) return 'People are confident, and many are buying.';
    return 'People are very confident. Prices can keep rising, or drop quickly, at levels like this.';
  }

  getColor(val: number): string {
    if (val <= 20)  return 'var(--tv-red)';
    if (val <= 40)  return '#FF6B35';
    if (val <= 60)  return 'var(--tv-gold)';
    // Greed (61-80) sits between the Neutral yellow and Extreme Greed green on the
    // fear->greed spectrum -- this used to return 'var(--tv-cyan)', the app's unrelated cyan
    // brand accent, which read as a totally different (and misleading) color here.
    if (val <= 80)  return '#AEEA00';
    return 'var(--tv-green)';
  }

  getEmoji(val: number): string {
    if (val <= 20)  return 'Extreme Fear';
    if (val <= 40)  return 'Fear';
    if (val <= 60)  return 'Neutral';
    if (val <= 80)  return 'Greed';
    return 'Extreme Greed';
  }

  /**
   * Returned whenever the real API fails, explicitly marked unavailable rather than a
   * fabricated "Neutral 50" reading that would be indistinguishable from genuine neutral
   * sentiment to a consumer that didn't check `available`. Fails closed instead of
   * inventing market data.
   */
  private unavailableData(): FearGreedData {
    return { value:0, classification:'Unavailable', timestamp:Date.now(), yesterday:0, lastWeek:0, lastMonth:0,
      meaning:'Data unavailable — source did not respond.', color:'var(--tv-text-3)', emoji:'—',
      history:[], available:false };
  }
}
