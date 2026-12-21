import { Component, inject, OnInit, ChangeDetectionStrategy } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router, RouterModule } from '@angular/router';
import { AuthService } from '../../services/auth.service';

@Component({
  selector: 'app-admin-login',
  imports: [FormsModule, RouterModule],
  changeDetection: ChangeDetectionStrategy.Eager,
  template: `
    <main class="wrap">
      <form (ngSubmit)="submit()">
        <h1>Admin sign in</h1>
        <label>Email <input type="email" name="email" [(ngModel)]="email" autocomplete="username" required [readonly]="codeSent"></label>
        <label>Password <input type="password" name="password" [(ngModel)]="password" autocomplete="current-password" required [readonly]="codeSent"></label>
        @if (codeSent) {
          <p class="note">We emailed a 6-digit code to the admin address. It works in this browser only.</p>
          <label>Code <input name="code" [(ngModel)]="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6" required></label>
        }
        @if (error) { <div class="err" role="alert">{{ error }}</div> }
        <button type="submit" [disabled]="busy || !email || !password || (codeSent && code.trim().length !== 6)">{{ busy ? 'Please wait…' : (codeSent ? 'Sign in' : 'Continue') }}</button>
        @if (codeSent) { <button type="button" class="link" (click)="startOver()">Start over</button> }
        <a routerLink="/">Back to TradeVision 360</a>
      </form>
    </main>`,
  styles: [`
    .wrap { min-height:100vh; display:flex; align-items:center; justify-content:center; background:var(--tv-bg-0); color:var(--tv-text-1); padding:20px; }
    form { width:100%; max-width:340px; display:flex; flex-direction:column; gap:12px; background:var(--tv-bg-1); border:1px solid var(--tv-line); border-radius:14px; padding:24px; }
    h1 { font-size:20px; margin:0 0 4px; }
    label { display:flex; flex-direction:column; gap:5px; font-size:12px; color:var(--tv-text-2); }
    input { background:var(--tv-bg-0); border:1px solid var(--tv-line); border-radius:8px; color:var(--tv-text-1); padding:10px; font-size:14px; }
    button { background:var(--tv-purple); border:0; border-radius:8px; color:#fff; padding:11px; font-weight:700; cursor:pointer; }
    button:disabled { opacity:0.5; cursor:default; }
    .err { color:var(--tv-red); font-size:12px; }
    .note { color:var(--tv-text-2); font-size:12px; margin:0; }
    button.link { background:none; color:var(--tv-text-2); font-weight:400; font-size:12px; padding:0; }
    a { color:var(--tv-text-2); font-size:12px; text-align:center; }
  `]
})
export class AdminLoginComponent implements OnInit {
  private auth = inject(AuthService);
  private router = inject(Router);
  email = '';
  password = '';
  code = '';
  codeSent = false;
  error = '';
  busy = false;

  async ngOnInit() {
    await this.auth.sessionReady;
    if (this.auth.isAdmin) this.router.navigate(['/admin']);
  }

  submit() {
    this.busy = true;
    this.error = '';
    this.auth.adminLogin(this.email, this.password, this.codeSent ? this.code.trim() : undefined).subscribe({
      next: (r: any) => {
        this.busy = false;
        if (r?.success && r?.data?.codeRequired) { this.codeSent = true; this.code = ''; return; }
        if (r?.success) { this.password = ''; this.router.navigate(['/admin']); return; }
        this.error = r?.message || 'Sign in failed.';
      },
      error: (e: any) => { this.busy = false; this.error = e?.error?.message || 'Sign in failed.'; }
    });
  }

  /** Back to email and password, for another account or a fresh code. */
  startOver() {
    this.codeSent = false;
    this.code = '';
    this.password = '';
    this.error = '';
  }
}
