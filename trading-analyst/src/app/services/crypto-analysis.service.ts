import { Injectable, inject } from '@angular/core';
import { TaEngineService, TradeCall, OHLCV } from './ta-engine.service';
import { SmcEngineService } from './smc-engine.service';
import { MarketRegimeService, RegimeState } from './market-regime.service';
import { VolumeProfileService, VolumeProfile } from './volume-profile.service';

export interface CryptoAnalysis {
  call: TradeCall;
  regime: RegimeState | null;
  smc: ReturnType<SmcEngineService['analyze']> | null;
  vp: VolumeProfile | null;
  /** The regime, SMC and volume-profile summaries the call was built with, for a later re-run. */
  inputs: { regime?: any; smc?: any; vp?: any };
}

/**
 * The crypto call: market regime, smart-money structure and volume profile on the chosen
 * timeframe, combined with the two next higher timeframes. The terminal and the crypto scanner
 * both use this, so a scan result and the chart give the same call for the same candles.
 */
@Injectable({ providedIn: 'root' })
export class CryptoAnalysisService {
  private ta     = inject(TaEngineService);
  private smcEng = inject(SmcEngineService);
  private regEng = inject(MarketRegimeService);
  private vpEng  = inject(VolumeProfileService);

  /** The two timeframes above `tf` that the call also reads, e.g. 4h → 1d, 1w. */
  higherTfs(tf: string): [string, string] {
    const a = this.ta.nextHigherTF(tf);
    return [a, this.ta.nextHigherTF(a)];
  }

  /** `fmt` writes the prices inside the explanations, e.g. in the currency the user chose. */
  analyze(symbol: string, base: OHLCV[], tf: string, htf1?: OHLCV[], htf2?: OHLCV[], fmt?: (price: number) => string): CryptoAnalysis {
    const regime = this.regEng.detect(base, symbol);
    const smc    = this.smcEng.analyze(base, symbol, fmt);
    const vp     = this.vpEng.analyze(base, undefined, fmt);

    const inputs = {
      regime: regime ? {
        regime: regime.regime, label: regime.label, emoji: regime.emoji, color: regime.color,
        confidence: regime.confidence,
        riskMultiplier: regime.strategy.riskMultiplier,
        slMultiplier: regime.strategy.slMultiplier,
        weightAdjustments: regime.weightAdjustments,
        strategy: regime.strategy,
        warnings: regime.warnings,
      } : undefined,
      smc: smc ? { bias: smc.bias, biasStrength: smc.biasStrength, entrySetup: smc.entrySetup, structureBreaks: smc.structureBreaks, orderBlocks: smc.orderBlocks } : undefined,
      vp: vp ? { priceLocation: vp.priceLocation, poc: vp.poc, vah: vp.vah, val: vp.val, bias: vp.bias, nearestHVN: vp.nearestHVN } : undefined,
    };

    const call = this.ta.analyzeWithMTF(
      base, symbol, tf,
      htf1 && htf1.length >= 30 ? htf1 : undefined,
      htf2 && htf2.length >= 30 ? htf2 : undefined,
      'CRYPTO', inputs.smc, undefined, inputs.vp, inputs.regime,
    );
    return { call, regime: regime ?? null, smc: smc ?? null, vp: vp ?? null, inputs };
  }
}
