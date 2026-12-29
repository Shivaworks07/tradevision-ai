import { Injectable, inject } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, map } from 'rxjs';
import { environment } from '../../environments/environment';

export type StockBotStyle = 'SWING' | 'INTRADAY' | 'MONTHLY';

export interface StockBotTrade {
  id: string;
  live: boolean;
  /** SWING (held for days, daily candles), INTRADAY (5m/15m candles, sold the same day) or MONTHLY (one of the trained
   *  model's 20 best stocks; no stop or target). Missing on old trades: swing. */
  style?: StockBotStyle;
  /** Monthly trades: the last picks dropped this stock, and it is sold at the next chance. */
  leaving?: boolean;
  /** The candle size the call was made on: 1d, 5m or 15m. */
  interval?: string;
  symbol: string;
  quantity: number;
  entryPrice: number;
  entryConfirmed: boolean;
  stopLoss: number;
  target: number;
  confidence: number;
  signal: string;
  /** How an intraday trade was chosen: an opening-range BREAKOUT (no confidence score) or the signal engine's buy call. */
  setup?: 'BREAKOUT' | 'SIGNAL';
  source?: 'STARRED' | 'NIFTY100' | 'MODEL';
  /** PENDING: buy sent, waiting for Angel One. CLOSING: sell sent, waiting for Angel One. */
  status: 'PENDING' | 'OPEN' | 'CLOSING' | 'CLOSED' | 'FAILED';
  requestedQuantity?: number;
  soldQuantity?: number;
  /** What the shares sold so far brought in, when a sale filled in parts. */
  soldValue?: number;
  /** True when the exit price is the stop price, because Angel One's fill price could not be found. */
  exitPriceEstimated?: boolean;
  /** Set when the bot could not tell what happened at Angel One and stopped acting on this trade. */
  needsReview?: boolean;
  exitReason?: 'TARGET' | 'STOP' | 'SIGNAL' | 'MANUAL' | 'BROKER_STOP' | 'SQUARE_OFF' | 'REPICK';
  exitPrice?: number;
  pnl?: number;
  gttRuleId?: string;
  note?: string;
  openedAt: string;
  closedAt?: string;
}

export interface StockBotView {
  broker: string;
  connected: boolean;
  clientCode?: string;
  keyHint?: string;
  accountName?: string;
  live: boolean;
  botEnabled: boolean;
  /** Set when the kill switch turned the bot off. */
  haltedAt?: string;
  haltReason?: string;
  maxPerTradeInr: number;
  maxOpenTrades: number;
  minConfidence: number;
  dailyLossLimitInr: number;
  /** Swing trades use maxPerTradeInr, maxOpenTrades and minConfidence above. */
  swingEnabled?: boolean;
  /** Intraday trades have their own limits; paper mode only for now. */
  intradayEnabled?: boolean;
  intradayInterval?: '5m' | '15m';
  intradayMaxPerTradeInr?: number;
  intradayMaxOpenTrades?: number;
  intradayMinConfidence?: number;
  /** BREAKOUT: buys today's first close above the 9:15 to 9:30 AM range, until breakoutLastBuy. SIGNAL: confident buy calls. */
  intradayEntry?: 'BREAKOUT' | 'SIGNAL';
  /** Intraday buys only while 60% of the Nifty 100 trade above their opening price. */
  intradayBreadthFilter?: boolean;
  /** Intraday buys only above today's VWAP. */
  intradayVwapFilter?: boolean;
  /** Intraday buys only when 1-hour candles also make a buy call. */
  intradayHourTrendFilter?: boolean;
  breakoutLastBuy?: string;
  /** IST times: no new intraday buys from intradayLastBuy; every intraday trade is sold from squareOffAt. */
  intradayLastBuy?: string;
  squareOffAt?: string;
  /** The most open trades swing or intraday may be set to. */
  maxOpenTradesLimit?: number;
  /** Monthly picks: the trained model's 20 best stocks, picked again every 20 trading days. Paper mode only. */
  monthlyEnabled?: boolean;
  monthlyPerStockInr?: number;
  monthlyStocks?: number;
  /** The trading day whose close the last picks were made from (IST date). */
  monthlyPickedOn?: string;
  /** Trading days until the next picks; 0 when they are due. */
  monthlyNextPickIn?: number;
  /** Picked but not bought yet: no price, or no sellers. Tried again until the day ends. */
  monthlyToBuy?: string[];
  watchList: 'STARRED' | 'STARRED_NIFTY100';
  scanSize: number;
  /** Market filters, each off until turned on: no buys while NIFTY is below its 50-day average;
   *  none of stocks weaker than NIFTY over 3 months; none trading under ₹10 crore a day; and none
   *  on a scheduled RBI policy day. */
  niftyTrendFilter?: boolean;
  strengthFilter?: boolean;
  liquidityFilter?: boolean;
  eventDayPause?: boolean;
  /** Skips buy calls of a kind that has been losing lately on past prices. Off by default. */
  skipLosingSetups?: boolean;
  lastScanAt?: string;
  lastLoginAt?: string;
  lastError?: string;
  lastErrorAt?: string;
  lastRunAt?: string;
  lastRunNote?: string;
  /** The last run's notes one by one: BLOCK stopped new buys, SKIP passed over stocks. */
  lastRunChecks?: { level: 'BLOCK' | 'SKIP' | 'INFO'; text: string }[];
  /** Every reason of the last trading day's runs, each kind once, with when it was first and last said. */
  dayLogDate?: string;
  dayLog?: { level: 'BLOCK' | 'SKIP' | 'INFO'; text: string; firstAt: string; lastAt: string; runs: number }[];
  marketOpen: boolean;
  trades: StockBotTrade[];
  /** Estimated Angel One charges on each closed trade, by trade id. */
  tradeCharges?: Record<string, number>;
  summary: StockBotSummary;
  summaryByStyle?: { SWING: StockBotSummary; INTRADAY: StockBotSummary; MONTHLY?: StockBotSummary };
}

export interface StockBotSummary {
  open: number; closed: number; wins: number; pnl: number; winRate: number | null;
  /** Estimated charges on the closed trades, the P&L after them, and the trades that made money after them. */
  charges?: number; netPnl?: number; netWins?: number;
}

export interface StockBotSettings {
  botEnabled?: boolean;
  live?: boolean;
  maxPerTradeInr?: number;
  maxOpenTrades?: number;
  minConfidence?: number;
  dailyLossLimitInr?: number;
  swingEnabled?: boolean;
  intradayEnabled?: boolean;
  intradayInterval?: '5m' | '15m';
  intradayMaxPerTradeInr?: number;
  intradayMaxOpenTrades?: number;
  intradayMinConfidence?: number;
  intradayEntry?: 'BREAKOUT' | 'SIGNAL';
  intradayBreadthFilter?: boolean;
  intradayVwapFilter?: boolean;
  intradayHourTrendFilter?: boolean;
  monthlyEnabled?: boolean;
  monthlyPerStockInr?: number;
  watchList?: 'STARRED' | 'STARRED_NIFTY100';
  niftyTrendFilter?: boolean;
  strengthFilter?: boolean;
  liquidityFilter?: boolean;
  eventDayPause?: boolean;
  skipLosingSetups?: boolean;
  pin?: string;
  /** The emailed code, needed with the PIN to switch to live. */
  otp?: string;
}

interface ApiResponse<T> { success: boolean; message: string; data: T; }

/** The stock bot's API: the Angel One connection, its settings and its trades. */
@Injectable({ providedIn: 'root' })
export class StockBotService {
  private http = inject(HttpClient);
  private readonly API = `${environment.apiUrl}/stock-bot`;

  view(): Observable<StockBotView> {
    return this.http.get<ApiResponse<StockBotView>>(this.API).pipe(map(r => r.data));
  }

  connect(body: { clientCode: string; apiKey: string; pin: string; totpSecret: string }): Observable<ApiResponse<StockBotView>> {
    return this.http.post<ApiResponse<StockBotView>>(`${this.API}/connect`, body);
  }

  test(): Observable<ApiResponse<{ accountName?: string; availableCash: number; holdings: number }>> {
    return this.http.post<ApiResponse<{ accountName?: string; availableCash: number; holdings: number }>>(`${this.API}/test`, {});
  }

  saveSettings(body: StockBotSettings): Observable<ApiResponse<StockBotView>> {
    return this.http.put<ApiResponse<StockBotView>>(`${this.API}/settings`, body);
  }

  disconnect(): Observable<ApiResponse<StockBotView>> {
    return this.http.delete<ApiResponse<StockBotView>>(`${this.API}/connect`);
  }

  close(tradeId: string): Observable<ApiResponse<StockBotView>> {
    return this.http.post<ApiResponse<StockBotView>>(`${this.API}/trades/${encodeURIComponent(tradeId)}/close`, {});
  }

  /** Emails the one-time code needed to switch to live trading. */
  requestLiveOtp(): Observable<ApiResponse<null>> {
    return this.http.post<ApiResponse<null>>(`${this.API}/live/request-otp`, {});
  }

  /** Tells the bot you have checked a flagged trade at Angel One, so it follows the trade up again. */
  markChecked(tradeId: string): Observable<ApiResponse<StockBotView>> {
    return this.http.post<ApiResponse<StockBotView>>(`${this.API}/trades/${encodeURIComponent(tradeId)}/checked`, {});
  }
}
