import { Injectable, inject } from '@angular/core';
import { TaEngineService, TradeCall } from './ta-engine.service';
import { SmcEngineService } from './smc-engine.service';
import { VolumeProfileService } from './volume-profile.service';
import { MarketRegimeService } from './market-regime.service';

export interface Candle { time: number; open: number; high: number; low: number; close: number; volume: number; }

/**
 * The stock call pipeline (smart-money structure, volume profile and market regime feeding the
 * multi-timeframe engine), shared by the stock cards and the scanner so both give the same call.
 */
@Injectable({ providedIn: 'root' })
export class StockAnalysisService {
  private ta        = inject(TaEngineService);
  private smcSvc    = inject(SmcEngineService);
  private vpSvc     = inject(VolumeProfileService);
  private regimeSvc = inject(MarketRegimeService);

  analyze(symbol: string, data: Candle[], higherTf: Candle[] | undefined, tf: string): TradeCall {
    const smc = this.smcSvc.analyze(data, symbol);
    const vp  = this.vpSvc.analyze(data);
    const smcForTA = { bias: smc.bias, biasStrength: smc.biasStrength, entrySetup: smc.entrySetup, structureBreaks: smc.structureBreaks, orderBlocks: smc.orderBlocks };
    const vpForTA  = { priceLocation: vp.priceLocation, poc: vp.poc, vah: vp.vah, val: vp.val, bias: vp.bias, nearestHVN: vp.nearestHVN };
    const reg = this.regimeSvc.detect(data, symbol);
    const regForTA = { regime: reg.regime, label: reg.label, emoji: reg.emoji, color: reg.color, confidence: reg.confidence, riskMultiplier: reg.strategy.riskMultiplier, slMultiplier: reg.strategy.slMultiplier, weightAdjustments: reg.weightAdjustments, strategy: reg.strategy, warnings: reg.warnings };
    return this.ta.analyzeWithMTF(data, symbol, tf, higherTf, undefined, 'STOCK', smcForTA, undefined, vpForTA, regForTA);
  }
}

/**
 * Groups candles into larger ones. `bucketOf` maps a candle time (seconds) to its group key;
 * a group takes its first open, last close, highest high, lowest low and summed volume.
 */
export function aggregate(candles: Candle[], bucketOf: (t: number) => number): Candle[] {
  const out: Candle[] = [];
  let key: number | null = null;
  for (const c of candles) {
    const k = bucketOf(c.time);
    const last = out[out.length - 1];
    if (k !== key || !last) {
      out.push({ ...c });
      key = k;
    } else {
      last.high = Math.max(last.high, c.high);
      last.low = Math.min(last.low, c.low);
      last.close = c.close;
      last.volume += c.volume;
    }
  }
  return out;
}

const IST = 19_800; // seconds east of UTC

/** Monday-start trading weeks in India time, from daily candles. */
export const toWeekly = (daily: Candle[]) =>
  // Day 0 of the epoch was a Thursday, so +3 starts each group on a Monday.
  aggregate(daily, t => Math.floor((Math.floor((t + IST) / 86_400) + 3) / 7));

/** Hourly candles aligned to NSE's 9:15 open (9:15, 10:15, ...), from 15-minute candles. */
export const toHourlyNse = (m15: Candle[]) =>
  aggregate(m15, t => Math.floor((t + IST - (9 * 3600 + 15 * 60)) / 3600));
