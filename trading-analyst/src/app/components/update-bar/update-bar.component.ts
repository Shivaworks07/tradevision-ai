import { ChangeDetectionStrategy, Component, inject } from '@angular/core';
import { UpdateService } from '../../services/update.service';

/** "New version ready", shown on every page when the app was updated while it stayed open. */
@Component({
  selector: 'app-update-bar',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div role="status">
      @if (updates.ready()) {
        <div class="bar">
          <span>New version ready</span>
          <button type="button" class="later" (click)="updates.later()">Later</button>
          <button type="button" class="now" (click)="updates.refresh()">Refresh</button>
        </div>
      }
    </div>`,
  styles: `
    /* Above the tab bar (450) and the feedback button (500), below the menu (600). */
    .bar { position:fixed;left:50%;transform:translateX(-50%);bottom:24px;z-index:550;display:flex;align-items:center;gap:8px;
      width:max-content;max-width:calc(100vw - 24px);box-sizing:border-box;padding:8px 8px 8px 18px;border-radius:14px;
      background:var(--tv-bg-1);color:var(--tv-text-1);border:1px solid var(--tv-line);box-shadow:0 12px 36px rgba(0,0,0,.35);font-size:14px;font-weight:600; }
    button { min-height:44px;padding:0 16px;border-radius:10px;font:inherit;cursor:pointer;border:0; }
    .later { background:none;color:var(--tv-text-2); }
    .now { background:var(--tv-cyan);color:var(--tv-bg-1); }
    @media (max-width: 768px) { .bar { bottom:calc(76px + env(safe-area-inset-bottom, 0px)); } }
  `,
})
export class UpdateBarComponent {
  readonly updates = inject(UpdateService);
}
