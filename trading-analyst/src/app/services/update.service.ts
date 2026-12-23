import { Injectable, inject, signal } from '@angular/core';
import { DOCUMENT } from '@angular/common';
import { NavigationError } from '@angular/router';

const CHECK_EVERY_MS = 10 * 60_000;
/** The page names its start-up file after its content, so a new version has a new name. */
const MAIN_FILE = /\bmain-[A-Za-z0-9_-]+\.js\b/;

/** Browsers' words for "a screen's file could not be loaded" (Chrome and Edge, Firefox, Safari). */
export function isMissingScreen(error: unknown): boolean {
  return /dynamically imported module|importing a module script failed/i.test(String((error as Error)?.message ?? error));
}

/**
 * Notices when a new version was released while the app stayed open. An open app keeps running the
 * version it started with, and the server no longer has that version's files for screens not opened
 * yet. Looks every 10 minutes while on screen, and whenever the app comes back to the front.
 */
@Injectable({ providedIn: 'root' })
export class UpdateService {
  private readonly doc = inject(DOCUMENT);
  private running: string | null = null;
  private newest: string | null = null;
  private lastLook = 0;

  /** True while a newer version waits for a refresh the user hasn't put off. */
  readonly ready = signal(false);

  init() {
    this.running = this.mainFile(Array.from(this.doc.scripts, s => s.getAttribute('src') ?? '').join(' '));
    // A development build has no version in its file names.
    if (!this.running) return;
    this.lastLook = Date.now();
    this.doc.addEventListener('visibilitychange', () => this.lookIfDue(60_000));
    setInterval(() => this.lookIfDue(CHECK_EVERY_MS - 1000), CHECK_EVERY_MS);
  }

  private lookIfDue(gapMs: number) {
    if (this.doc.visibilityState === 'visible' && Date.now() - this.lastLook >= gapMs) void this.check();
  }

  /** Asks the server for the page again; true when it names a newer version than the one running. */
  async check(): Promise<boolean> {
    if (!this.running) return false;
    this.lastLook = Date.now();
    let found: string | null = null;
    try {
      // Without cookies: this only reads the public page, and must not replace the security cookie of a request on its way.
      const page = await this.fetchPage('/app', { cache: 'no-store', credentials: 'omit' });
      if (page.ok) found = this.mainFile(await page.text());
    } catch { /* offline, or the server is restarting: look again later */ }
    if (!found || found === this.running) return false;
    if (found !== this.newest) { this.newest = found; this.ready.set(true); }
    return true;
  }

  /** Hides the message until the version after this one. */
  later() { this.ready.set(false); }

  refresh() { this.go(null); }

  /** A screen that no longer exists on the server: open it in the new version. Without one, it is a connection problem and reloading wouldn't help. */
  async onNavigationError(e: NavigationError): Promise<void> {
    if (isMissingScreen(e.error) && await this.check()) this.go(e.url);
  }

  private mainFile(text: string): string | null { return MAIN_FILE.exec(text)?.[0] ?? null; }

  /** Replaced in tests. */
  fetchPage = (url: string, init: RequestInit): Promise<Response> => fetch(url, init);
  go = (url: string | null): void => { if (url) location.assign(url); else location.reload(); };
}
