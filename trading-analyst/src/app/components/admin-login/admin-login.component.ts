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
        <label>Email <input type="email" name="email" [(ngModel)]="email" autocomplete="username" required></label>
        <label>Password <input type="password" name="password" [(ngModel)]="password" autocomplete="current-password" required></label>
        @if (error) { <div class="err" role="alert">{{ error }}</div> }
        <button type="submit" [disabled]="busy || !email || !password">{{ busy ? 'Signing in…' : 'Sign in' }}</button>
        <a routerLink="/">Back to TradeVision</a>
      </form>
    </main>`,
  styles: [`
    .wrap { min-height:100vh; display:flex; align-items:center; justify-content:center; background:#080C18; color:#E8EDF5; padding:20px; }
    form { width:100%; max-width:340px; display:flex; flex-direction:column; gap:12px; background:#0F1525; border:1px solid #1E2D4A; border-radius:14px; padding:24px; }
    h1 { font-size:20px; margin:0 0 4px; }
    label { display:flex; flex-direction:column; gap:5px; font-size:12px; color:#8895B3; }
    input { background:#080C18; border:1px solid #1E2D4A; border-radius:8px; color:#E8EDF5; padding:10px; font-size:14px; }
    button { background:#7B61FF; border:0; border-radius:8px; color:#fff; padding:11px; font-weight:700; cursor:pointer; }
    button:disabled { opacity:0.5; cursor:default; }
    .err { color:#FF3B5C; font-size:12px; }
    a { color:#8895B3; font-size:12px; text-align:center; }
  `]
})
export class AdminLoginComponent implements OnInit {
  private auth = inject(AuthService);
  private router = inject(Router);
  email = '';
  password = '';
  error = '';
  busy = false;

  async ngOnInit() {
    await this.auth.sessionReady;
    if (this.auth.isAdmin) this.router.navigate(['/admin']);
  }

  submit() {
    this.busy = true;
    this.error = '';
    this.auth.adminLogin(this.email, this.password).subscribe({
      next: (r: any) => {
        this.busy = false;
        this.password = '';
        if (r?.success) this.router.navigate(['/admin']);
        else this.error = r?.message || 'Sign in failed.';
      },
      error: (e: any) => { this.busy = false; this.error = e?.error?.message || 'Sign in failed.'; }
    });
  }
}
