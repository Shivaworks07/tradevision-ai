import { Component, ChangeDetectionStrategy, inject } from '@angular/core';
import { ThemeService } from './services/theme.service';
import { CanonicalUrlService } from './services/canonical-url.service';
import { RouterOutlet } from '@angular/router';


@Component({
    selector: 'app-root',
    imports: [RouterOutlet],
    changeDetection: ChangeDetectionStrategy.Eager,
    template: `<router-outlet></router-outlet>`
})
export class AppComponent {
  // Created at start-up so the saved theme applies before any page renders.
  private readonly theme = inject(ThemeService);
  // Points each page's canonical link at its own address, for search engines.
  private readonly canonical = inject(CanonicalUrlService);
}
