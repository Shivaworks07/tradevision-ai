import { Component, inject, OnInit, ChangeDetectionStrategy } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { HttpClient, HttpParams } from '@angular/common/http';
import { Router, RouterModule } from '@angular/router';
import { environment } from '../../../environments/environment';
import { AuthService } from '../../services/auth.service';
import { PagerComponent } from '../../shared/pager.component';
import { AdminComponent } from '../admin/admin.component';

type Tab = 'overview' | 'users' | 'api' | 'errors' | 'incidents' | 'activity' | 'system';

/** The admin's own screens, separate from the trading app. */
@Component({
  selector: 'app-admin-panel',
  imports: [CommonModule, FormsModule, RouterModule, PagerComponent, AdminComponent],
  templateUrl: './admin-panel.component.html',
  changeDetection: ChangeDetectionStrategy.Eager,
  styleUrls: ['./admin-panel.component.scss']
})
export class AdminPanelComponent implements OnInit {
  private http = inject(HttpClient);
  private router = inject(Router);
  auth = inject(AuthService);
  private readonly API = `${environment.apiUrl}/admin/console`;

  readonly tabs: { id: Tab; label: string }[] = [
    { id: 'overview', label: 'Overview' }, { id: 'users', label: 'Users' }, { id: 'api', label: 'API speed' },
    { id: 'errors', label: 'Errors' }, { id: 'incidents', label: 'Incidents' }, { id: 'activity', label: 'Admin activity' },
    { id: 'system', label: 'System' },
  ];
  tab: Tab = 'overview';
  page = 0;
  /** The current tab's page of records. */
  list: { items: any[]; page: number; size: number; total: number } | null = null;
  stats: any = null;
  detail: any = null;
  perf: any = null;
  system: any = null;
  error = '';
  notice = '';
  busy = false;

  search = '';
  userFilter = 'ALL';
  hours = 24;
  sort = 'p95';
  openOnly = true;
  /** Ignores replies to requests that a newer tab, page or filter has replaced. */
  private requestNo = 0;

  ngOnInit() { this.auth.sessionReady.then(() => this.open('overview')); }

  open(tab: Tab) {
    this.tab = tab;
    this.detail = null;
    this.notice = '';
    this.load(0);
  }

  load(page = this.page) {
    this.page = page;
    this.error = '';
    this.list = null;
    const no = ++this.requestNo;
    const current = () => no === this.requestNo;
    if (this.tab === 'overview') return;
    if (this.tab === 'users') {
      this.get('user-stats', {}, d => { if (current()) this.stats = d; });
      this.get('users', { search: this.search, filter: this.userFilter, page }, d => { if (current()) this.list = d; });
    } else if (this.tab === 'api') {
      this.get('performance', { hours: this.hours, sort: this.sort, page }, d => {
        if (current()) { this.perf = d; this.list = d.endpoints; }
      });
    } else if (this.tab === 'errors') {
      this.get('errors', { page }, d => { if (current()) this.list = d; });
    } else if (this.tab === 'incidents') {
      this.get('incidents', { openOnly: this.openOnly, page }, d => { if (current()) this.list = d; });
    } else if (this.tab === 'activity') {
      this.get('actions', { page }, d => { if (current()) this.list = d; });
    } else {
      this.get('system', {}, d => { if (current()) this.system = d; });
    }
  }

  closeUser() { this.detail = null; this.notice = ''; }

  showUser(id: string) {
    this.get(`users/${id}`, {}, d => this.detail = d);
  }

  signOutUser() {
    const user = this.detail.account.user;
    if (!confirm(`Sign ${this.who(user)} out of every device?`)) return;
    this.act(`users/${user.id}/sign-out`, 'Signed out.');
  }

  setBlocked(blocked: boolean) {
    const user = this.detail.account.user;
    const question = blocked
      ? `Block ${this.who(user)}? They are signed out and their auto-trading is halted. Open positions stay protected.`
      : `Unblock ${this.who(user)}? Their trading stays halted until they resume it.`;
    if (!confirm(question)) return;
    this.act(`users/${user.id}/blocked?value=${blocked}`, blocked ? 'Blocked.' : 'Unblocked.');
  }

  who(u: any): string { return u?.email || u?.mobile || u?.id; }

  uptime(seconds: number): string {
    const d = Math.floor(seconds / 86400), h = Math.floor(seconds % 86400 / 3600), m = Math.floor(seconds % 3600 / 60);
    return d ? `${d}d ${h}h` : h ? `${h}h ${m}m` : `${m}m`;
  }

  logout() {
    this.auth.logout();
    this.router.navigate(['/admin-login']);
  }

  private act(path: string, done: string) {
    this.busy = true;
    const id = this.detail.account.user.id;
    const after = (message: string) => { this.busy = false; this.load(); this.showUser(id); this.notice = message; };
    this.http.post<any>(`${this.API}/${path}`, {}).subscribe({
      next: () => after(done),
      error: e => after(e?.error?.message || 'That did not work.')
    });
  }

  private get(path: string, query: Record<string, string | number | boolean>, apply: (data: any) => void) {
    this.http.get<any>(`${this.API}/${path}`, { params: new HttpParams({ fromObject: query }) }).subscribe({
      next: r => apply(r.data),
      error: e => this.error = e?.error?.message || 'Could not load. Try again.'
    });
  }
}
