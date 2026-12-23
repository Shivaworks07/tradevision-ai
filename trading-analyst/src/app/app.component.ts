import { Component, ChangeDetectionStrategy, inject } from '@angular/core';
import { ThemeService } from './services/theme.service';
import { CanonicalUrlService } from './services/canonical-url.service';
import { PwaService } from './services/pwa.service';
import { UpdateService } from './services/update.service';
import { UpdateBarComponent } from './components/update-bar/update-bar.component';
import { RouterOutlet } from '@angular/router';


@Component({
    selector: 'app-root',
    imports: [RouterOutlet, UpdateBarComponent],
    changeDetection: ChangeDetectionStrategy.Eager,
    template: `<router-outlet></router-outlet><app-update-bar></app-update-bar>`
})
export class AppComponent {
  // Created at start-up so the saved theme applies before any page renders.
  private readonly theme = inject(ThemeService);
  // Points each page's canonical link at its own address, for search engines.
  private readonly canonical = inject(CanonicalUrlService);

  constructor() {
    // Install as an app, and alerts while it is closed. Started on every page, so the browser's
    // install prompt (fired once, early) isn't missed.
    inject(PwaService).init();
    // Says when a new version was released while the app stayed open.
    inject(UpdateService).init();
  }
}
