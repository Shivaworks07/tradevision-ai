import { Component, ChangeDetectionStrategy, inject } from '@angular/core';
import { ThemeService } from './services/theme.service';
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
}
