import { DOCUMENT } from '@angular/common';
import { Injectable, inject } from '@angular/core';
import { NavigationEnd, Router } from '@angular/router';
import { filter } from 'rxjs';

/**
 * Keeps the page's canonical link on its own address (https://tradevision360.in/terms, not the
 * home page that index.html names), so a search engine indexes each public page as itself.
 */
@Injectable({ providedIn: 'root' })
export class CanonicalUrlService {
  static readonly SITE = 'https://tradevision360.in';
  private readonly doc = inject(DOCUMENT);

  constructor() {
    inject(Router).events.pipe(filter((e): e is NavigationEnd => e instanceof NavigationEnd))
      .subscribe(e => this.set(e.urlAfterRedirects));
  }

  set(url: string) {
    const path = (url || '/').split(/[?#]/)[0] || '/';
    let link = this.doc.head.querySelector<HTMLLinkElement>('link[rel="canonical"]');
    if (!link) {
      link = this.doc.createElement('link');
      link.rel = 'canonical';
      this.doc.head.appendChild(link);
    }
    link.href = CanonicalUrlService.SITE + (path === '/' ? '/' : path.replace(/\/+$/, ''));
  }
}
