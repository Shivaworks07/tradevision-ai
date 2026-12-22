import { ChangeDetectionStrategy, Component, computed, inject, input } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { CalibrationService, groupFor, testedRate } from '../services/calibration.service';

/**
 * How often calls like this one reached Target 1 before the stop on past prices, shown beside
 * every confidence score: the score only says how strongly the indicators agree.
 */
@Component({
  selector: 'app-tested-rate',
  template: `
    @if (rate(); as r) {
      @if (short()) {
        <span class="tr" [class.lost]="r.lost" [class.made]="r.lost === false" [title]="r.text">{{ r.short }}</span>
      } @else {
        <span class="tr long" [class.lost]="r.lost" [class.made]="r.lost === false">{{ r.text }}</span>
      }
    }`,
  styles: `
    .tr { font-family:'Space Grotesk',sans-serif; font-size:11px; font-weight:600; line-height:1.4; color:var(--tv-text-3); white-space:nowrap; }
    .tr.long { white-space:normal; font-weight:500; font-size:12px; }
    .lost { color:var(--tv-red); }
    .made { color:var(--tv-green); }
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class TestedRateComponent {
  readonly market = input.required<string>();
  readonly timeframe = input<string | undefined>();
  readonly direction = input.required<string>();
  readonly confidence = input.required<number>();
  /** A few words for lists, with the full sentence on hover. */
  readonly short = input(false);

  private readonly view = toSignal(inject(CalibrationService).view());

  readonly rate = computed(() => {
    const v = this.view(), d = this.direction();
    // Nothing to say while loading, when the record can't be read, or for a call to wait.
    if (!v?.result?.groups?.length || (d !== 'LONG' && d !== 'SHORT')) return null;
    return testedRate(groupFor(v.result, this.market(), this.timeframe() || '', d, this.confidence()));
  });
}
