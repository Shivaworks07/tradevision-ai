import { Component, Input, ChangeDetectionStrategy } from '@angular/core';


@Component({
    selector: 'app-analytics-table',
    imports: [],
    template: `
    <div class="at-wrap">
      <div class="at-header">
        <span>Name</span><span>Trades</span><span>Win %</span><span>Profit Factor</span><span>Avg R</span><span>Bar</span>
      </div>
      @for (r of rows; track r) {
        <div class="at-row">
          <span class="at-name">{{fmt(r.label)}}</span>
          <span class="at-num">{{r.trades}}</span>
          <span [style.color]="wrColor(r.winRate)">{{r.winRate}}%</span>
          <span class="at-pf" [style.color]="pfColor(r.profitFactor)">{{r.profitFactor}}</span>
          <span [style.color]="r.avgR>=0?'var(--tv-green)':'var(--tv-red)'">{{r.avgR>=0?'+':''}}{{r.avgR}}R</span>
          <div class="at-bar-wrap">
            <div class="at-bar" [style.width.%]="pfBar(r.profitFactor)" [style.background]="pfColor(r.profitFactor)"></div>
          </div>
        </div>
      }
      @if (!rows?.length) {
        <div class="at-empty">No data yet for this breakdown.</div>
      }
    </div>
    `,
    changeDetection: ChangeDetectionStrategy.Eager,
    styles: [`
    .at-wrap { border:1px solid var(--tv-line); border-radius:10px; overflow:hidden; }
    .at-header { display:grid; grid-template-columns:1.5fr 70px 70px 110px 70px 120px; gap:8px; padding:8px 14px; background:var(--tv-bg-0); font-size:11px; color:var(--tv-text-3); text-transform:uppercase; letter-spacing:0.5px; }
    .at-row { display:grid; grid-template-columns:1.5fr 70px 70px 110px 70px 120px; gap:8px; padding:8px 14px; font-size:11px; border-bottom:1px solid var(--tv-bg-0); align-items:center; transition:background 0.1s;
      &:hover { background:rgba(var(--tv-ink-rgb),0.02); }
      &:last-child { border-bottom:none; }
      .at-name { color:var(--tv-text-1); font-weight:600; text-transform:capitalize; }
      .at-num { color:var(--tv-text-2); font-family:'JetBrains Mono',monospace; }
      .at-pf { font-family:'JetBrains Mono',monospace; font-weight:700; }
    }
    .at-bar-wrap { height:6px; background:var(--tv-bg-3); border-radius:3px; overflow:hidden;
      .at-bar { height:100%; border-radius:3px; opacity:0.7; transition:width 0.5s ease; }
    }
    .at-empty { padding:20px; text-align:center; color:var(--tv-text-3); font-size:12px; }
  `]
})
export class AnalyticsTableComponent {
  @Input() rows: any[] = [];
  @Input() maxPF = 3;
  @Input() pfColor: (pf: number) => string = () => 'var(--tv-text-2)';
  @Input() wrColor: (wr: number) => string = () => 'var(--tv-text-2)';
  pfBar(pf: number): number { return this.maxPF > 0 ? Math.min((pf/this.maxPF)*100, 100) : 0; }
  fmt(s: string): string { return s ? s.replace(/_/g,' ') : ''; }
}
