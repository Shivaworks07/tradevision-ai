import { Component, OnInit, inject, signal, ChangeDetectionStrategy } from '@angular/core';
import { CommonModule } from '@angular/common';
import { AuthService } from '../../services/auth.service';
import { CalibrationService, CalibrationView, CalibrationGroup, MIN_MEASURED, rText, losingLately } from '../../services/calibration.service';
import { serverTime } from '../../shared/format';

/**
 * The call engine's record measured on past candles: how often each kind of call reached Target 1
 * before its stop, in the older years and in the most recent year held out from them, and the
 * two ways of selling compared. A report only: neither bot changes because of it.
 */
@Component({
  selector: 'app-measured-record',
  imports: [CommonModule],
  templateUrl: './measured-record.component.html',
  styleUrls: ['./measured-record.component.scss'],
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class MeasuredRecordComponent implements OnInit {
  private api = inject(CalibrationService);
  auth = inject(AuthService);

  view = signal<CalibrationView | null>(null);
  loaded = signal(false);
  runMessage = signal('');
  readonly min = MIN_MEASURED;
  readonly r = rText;
  readonly losing = losingLately;

  ngOnInit() { this.load(); }

  load(fresh = false) {
    this.api.view(fresh).subscribe(v => { this.view.set(v); this.loaded.set(true); });
  }

  runNow() {
    this.api.run().subscribe({
      next: r => { this.runMessage.set(r.message); this.load(true); },
      error: () => this.runMessage.set('Could not start a measurement.'),
    });
  }

  /** Groups with enough calls to say anything, in a steady order. */
  rows(): CalibrationGroup[] {
    const order = ['<60', '60-70', '70-80', '80+'];
    return (this.view()?.result?.groups || [])
      .filter(g => g.all.trades >= MIN_MEASURED)
      .sort((a, b) => a.market.localeCompare(b.market) || tfRank(a.timeframe) - tfRank(b.timeframe)
        || a.direction.localeCompare(b.direction) || order.indexOf(a.bucket) - order.indexOf(b.bucket));
  }

  when(iso?: string): string { return iso ? new Date(serverTime(iso)).toLocaleString('en-IN', { dateStyle: 'medium', timeStyle: 'short' }) : ''; }
  label(market: string, tf: string): string { return `${market === 'STOCK' ? 'NSE stocks' : 'Crypto'} · ${tf}`; }
}

function tfRank(tf: string): number { return ['15m', '30m', '1h', '4h', '1d'].indexOf(tf); }
