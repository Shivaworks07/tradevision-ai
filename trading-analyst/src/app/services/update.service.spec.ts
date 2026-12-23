import { TestBed } from '@angular/core/testing';
import { NavigationError } from '@angular/router';
import { UpdateService, isMissingScreen } from './update.service';
import { UpdateBarComponent } from '../components/update-bar/update-bar.component';

describe('UpdateService', () => {
  let doc: any, onVisible: () => void, svc: UpdateService, went: (string | null)[], live: string | Error, ask: jasmine.Spy;
  const page = (v: string) => `<html><script src="polyfills-A1.js"></script><script src="${v}" type="module"></script></html>`;

  function start(running = 'main-OLD1.js') {
    doc = { visibilityState: 'visible', scripts: [{ getAttribute: () => 'polyfills-A1.js' }, { getAttribute: () => running }],
      addEventListener: (_: string, f: () => void) => { onVisible = f; } };
    svc = TestBed.runInInjectionContext(() => new UpdateService());
    (svc as any).doc = doc;
    went = [];
    live = page('main-OLD1.js');
    ask = spyOn(svc, 'fetchPage').and.callFake(async () => { if (live instanceof Error) throw live; return new Response(live); });
    svc.go = u => { went.push(u); };
    svc.init();
  }

  beforeEach(() => { jasmine.clock().install(); jasmine.clock().mockDate(new Date(2026, 11, 23)); });
  afterEach(() => jasmine.clock().uninstall());

  it('says so only when the server has another version, and stays quiet after Later until the next one', async () => {
    start();
    expect(await svc.check()).toBeFalse();
    expect(svc.ready()).toBeFalse();
    live = page('main-NEW2.js');
    expect(await svc.check()).toBeTrue();
    expect(svc.ready()).toBeTrue();
    svc.later();
    await svc.check();
    expect(svc.ready()).toBeFalse();
    live = page('main-NEW3.js');
    await svc.check();
    expect(svc.ready()).toBeTrue();
    expect(ask.calls.mostRecent().args[1]).toEqual({ cache: 'no-store', credentials: 'omit' });
  });

  it('is not fooled by a restarting server or a lost connection', async () => {
    start();
    live = '<h1>502 Bad Gateway</h1>';
    expect(await svc.check()).toBeFalse();
    live = new Error('Failed to fetch');
    expect(await svc.check()).toBeFalse();
    expect(svc.ready()).toBeFalse();
  });

  it('looks every 10 minutes on screen and when the app comes back, but not in a burst', () => {
    start();
    onVisible();
    expect(ask).not.toHaveBeenCalled();
    jasmine.clock().tick(61_000);
    onVisible(); onVisible();
    expect(ask).toHaveBeenCalledTimes(1);
    jasmine.clock().tick(20 * 60_000);
    expect(ask.calls.count()).toBeGreaterThanOrEqual(2);
    const n = ask.calls.count();
    doc.visibilityState = 'hidden';
    jasmine.clock().tick(60 * 60_000);
    expect(ask).toHaveBeenCalledTimes(n);
  });

  it('opens a screen whose file is gone in the new version, and never reloads without one', async () => {
    start();
    const gone = new NavigationError(1, '/app/ipo', new TypeError('Failed to fetch dynamically imported module: https://x/chunk-A.js'));
    await svc.onNavigationError(gone);
    expect(went).toEqual([]);
    live = page('main-NEW2.js');
    await svc.onNavigationError(new NavigationError(2, '/app/ipo', new Error('some other fault')));
    expect(went).toEqual([]);
    await svc.onNavigationError(gone);
    expect(went).toEqual(['/app/ipo']);
  });

  it('knows each browser\'s wording', () => {
    for (const m of ['Failed to fetch dynamically imported module: x', 'error loading dynamically imported module: x', 'Importing a module script failed.']) expect(isMissingScreen(new TypeError(m))).toBeTrue();
    expect(isMissingScreen(new Error('403'))).toBeFalse();
    expect(isMissingScreen(null)).toBeFalse();
  });

  it('does nothing in a development build', async () => {
    start('main.js');
    expect(await svc.check()).toBeFalse();
    expect(ask).not.toHaveBeenCalled();
  });

  it('shows a bar whose buttons refresh or put it off', () => {
    const f = TestBed.createComponent(UpdateBarComponent), el = f.nativeElement as HTMLElement, s = TestBed.inject(UpdateService);
    const go = jasmine.createSpy('go');
    s.go = go;
    f.detectChanges();
    expect(el.textContent!.trim()).toBe('');
    s.ready.set(true); f.detectChanges();
    expect(el.textContent).toContain('New version ready');
    (el.querySelector('.now') as HTMLElement).click();
    expect(go).toHaveBeenCalledOnceWith(null);
    (el.querySelector('.later') as HTMLElement).click(); f.detectChanges();
    expect(el.querySelector('.bar')).toBeNull();
  });
});
