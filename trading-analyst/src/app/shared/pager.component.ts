import { Component, EventEmitter, Input, Output, ChangeDetectionStrategy } from '@angular/core';

/** Previous / next for a server-paged list. Pages start at 0. Hidden when everything fits on one. */
@Component({
  selector: 'app-pager',
  changeDetection: ChangeDetectionStrategy.Eager,
  template: `
    @if (total > size || page > 0) {
      <div class="pager">
        <button type="button" [disabled]="page === 0" (click)="pageChange.emit(page - 1)">← Prev</button>
        <span>Page {{ page + 1 }} of {{ pages }} · {{ total }} records</span>
        <button type="button" [disabled]="page + 1 >= pages" (click)="pageChange.emit(page + 1)">Next →</button>
      </div>
    }`,
  styles: [`
    .pager { display:flex; align-items:center; justify-content:center; gap:12px; flex-wrap:wrap; padding:10px 0; font-size:11px; color:var(--tv-text-2); }
    button { background:var(--tv-bg-1); border:1px solid var(--tv-line); border-radius:8px; color:var(--tv-text-1); padding:6px 12px; font-size:11px; cursor:pointer; }
    button:disabled { opacity:0.4; cursor:default; }
  `]
})
export class PagerComponent {
  @Input() page = 0;
  @Input() size = 20;
  @Input() total = 0;
  @Output() pageChange = new EventEmitter<number>();
  get pages(): number { return Math.max(1, Math.ceil(this.total / this.size)); }
}
