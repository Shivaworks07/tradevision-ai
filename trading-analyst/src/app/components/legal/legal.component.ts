import { Component, ChangeDetectionStrategy, inject } from '@angular/core';
import { ActivatedRoute, RouterLink } from '@angular/router';

/** The Terms and Privacy pages. The route's data says which one to show. */
@Component({
    selector: 'app-legal',
    imports: [RouterLink],
    templateUrl: './legal.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styles: [`
      .legal { max-width: 720px; margin: 0 auto; padding: 32px 20px 64px; line-height: 1.7; color: var(--tv-text-1); }
      .legal-wrap { background: var(--tv-bg-0); min-height: 100vh; font-family: 'Space Grotesk', sans-serif; }
      h1 { font-size: 26px; } h2 { font-size: 16px; margin-top: 28px; }
      a { color: var(--tv-cyan); }
    `]
})
export class LegalComponent {
  readonly page: 'terms' | 'privacy' = inject(ActivatedRoute).snapshot.data['page'] === 'privacy' ? 'privacy' : 'terms';
}
