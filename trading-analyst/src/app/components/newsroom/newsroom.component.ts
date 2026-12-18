import { Component, OnInit, OnDestroy, inject, ChangeDetectionStrategy } from '@angular/core';

import { HttpClient } from '@angular/common/http';
import { Subscription } from 'rxjs';
import { catchError } from 'rxjs/operators';
import { of } from 'rxjs';
import { environment } from '../../../environments/environment';

interface NewsItem {
  id: string; title: string; summary: string; url: string;
  source: string; category: string; publishedAt: string;
  imageUrl: string; publishedMs: number;
}

@Component({
    selector: 'app-newsroom',
    imports: [],
    templateUrl: './newsroom.component.html',
    changeDetection: ChangeDetectionStrategy.Eager,
    styleUrls: ['./newsroom.component.scss']
})
export class NewsroomComponent implements OnInit, OnDestroy {
  private http = inject(HttpClient);

  articles:    NewsItem[] = [];
  loading      = true;
  error        = '';
  activeTab    = 'ALL';
  lastUpdated  = '';
  private sub?: Subscription;
  private refreshTimer?: any;

  readonly tabs = [
    { label:'All',           value:'ALL',    icon:'🌐' },
    { label:'Indian Stocks', value:'STOCKS', icon:'🇮🇳' },
    { label:'Crypto',        value:'CRYPTO', icon:'₿'  },
    // Forex is hidden for now; uncomment with the Forex tab.
    // { label:'Forex',         value:'FOREX',  icon:'💱' },
    { label:'IPO',           value:'IPO',    icon:'🚀' },
    { label:'Gold',          value:'GOLD',   icon:'🥇' },
    { label:'Global',        value:'GLOBAL', icon:'📰' },
  ];

  readonly catColors: Record<string,string> = {
    CRYPTO:'#F7931A', STOCKS:'var(--tv-green)', FOREX:'var(--tv-cyan)',
    IPO:'var(--tv-purple)', GOLD:'var(--tv-gold)', GLOBAL:'var(--tv-text-2)'
  };

  ngOnInit() { this.fetch(); }

  ngOnDestroy() {
    this.sub?.unsubscribe();
    clearTimeout(this.refreshTimer);
  }

  setTab(tab: string) {
    this.activeTab = tab;
    this.loading   = true;
    this.articles  = [];
    this.fetch();
  }

  private fetch() {
    this.sub?.unsubscribe();
    this.sub = this.http.get<any>(
      `${environment.apiUrl}/news?category=${this.activeTab}&limit=50`
    ).pipe(catchError(() => of(null))).subscribe(r => {
      if (!r) { this.error = 'Could not load news.'; this.loading = false; return; }
      this.articles    = r?.data?.articles || [];
      this.loading     = false;
      this.error       = '';
      const ts = r?.data?.lastUpdated;
      this.lastUpdated = ts ? new Date(ts).toLocaleTimeString('en-IN',{hour:'2-digit',minute:'2-digit'}) : '';

      // Re-fetch every 5 min ONLY while on this page
      clearTimeout(this.refreshTimer);
      this.refreshTimer = setTimeout(() => {
        if (this.articles.length > 0) this.fetch();
      }, 300_000);
    });
  }

  timeAgo(ms: number): string {
    if (!ms) return '';
    const diff = Date.now() - ms;
    const m = Math.floor(diff/60000);
    if (m < 1)  return 'Just now';
    if (m < 60) return `${m}m ago`;
    const h = Math.floor(m/60);
    if (h < 24) return `${h}h ago`;
    return `${Math.floor(h/24)}d ago`;
  }

  catColor(cat: string) { return this.catColors[cat] || 'var(--tv-text-3)'; }
  trackById(_: number, item: NewsItem) { return item.id; }

  /** Image URLs whose load failed; those cards fall back to the source-letter tile. */
  private failedImages = new Set<string>();
  /** Only https images are shown: the page's CSP allows no other remote scheme. */
  showImage(a: NewsItem): boolean {
    return !!a.imageUrl && a.imageUrl.startsWith('https://') && !this.failedImages.has(a.imageUrl);
  }
  imageFailed(a: NewsItem) { this.failedImages.add(a.imageUrl); }
}
