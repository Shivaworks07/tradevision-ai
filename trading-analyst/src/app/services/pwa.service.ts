import { Injectable, inject, signal } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';
import { environment } from '../../environments/environment';

/** The browser's install prompt event (not in TypeScript's DOM types yet). */
interface InstallPromptEvent extends Event {
  prompt(): Promise<void>;
  userChoice: Promise<{ outcome: 'accepted' | 'dismissed' }>;
}

export type PushState = 'unsupported' | 'needs-install' | 'blocked' | 'off' | 'on';

/**
 * Install as an app, and alerts while the app is closed.
 *
 * The service worker (/sw.js) is registered once at start. It caches nothing; it only lets the
 * app be installed, shows pushed alerts and opens the page an alert links to.
 */
@Injectable({ providedIn: 'root' })
export class PwaService {
  private http = inject(HttpClient);
  private readonly API = `${environment.apiUrl}/push`;
  private installEvent: InstallPromptEvent | null = null;
  private registration: Promise<ServiceWorkerRegistration | null> = Promise.resolve(null);

  /** True when the browser offers its own install prompt (Chrome, Edge, Samsung on Android and desktop). */
  readonly canInstall = signal(false);
  readonly installed  = signal(false);
  readonly pushState  = signal<PushState>('unsupported');

  /** iPhone and iPad: installing is Share → Add to Home Screen, and push works only once installed. */
  readonly isIos = /iphone|ipad|ipod/i.test(navigator.userAgent)
    || (navigator.platform === 'MacIntel' && (navigator as any).maxTouchPoints > 1);

  init() {
    this.installed.set(this.runningInstalled());
    window.addEventListener('beforeinstallprompt', (e: Event) => {
      e.preventDefault();
      this.installEvent = e as InstallPromptEvent;
      this.canInstall.set(true);
    });
    window.addEventListener('appinstalled', () => {
      this.installEvent = null;
      this.canInstall.set(false);
      this.installed.set(true);
    });
    if (!('serviceWorker' in navigator)) return;
    this.registration = navigator.serviceWorker.register('/sw.js', { scope: '/' })
      .catch(() => null);
    // A tapped alert when the window couldn't navigate itself.
    navigator.serviceWorker.addEventListener('message', (e: MessageEvent) => {
      const url = e.data?.type === 'open' ? e.data.url : null;
      if (typeof url === 'string' && url.startsWith('/') && !url.startsWith('//')) window.location.assign(url);
    });
    this.refreshPushState();
  }

  private runningInstalled(): boolean {
    return window.matchMedia?.('(display-mode: standalone)').matches || (navigator as any).standalone === true;
  }

  async install(): Promise<boolean> {
    const e = this.installEvent;
    if (!e) return false;
    await e.prompt();
    const choice = await e.userChoice;
    this.installEvent = null;
    this.canInstall.set(false);
    return choice.outcome === 'accepted';
  }

  /** The service worker, for showing a notification Android allows (it refuses `new Notification`). */
  async worker(): Promise<ServiceWorkerRegistration | null> {
    if (!('serviceWorker' in navigator)) return null;
    const reg = await this.registration;
    return reg ? navigator.serviceWorker.ready : null;
  }

  async refreshPushState(): Promise<PushState> {
    let state: PushState;
    if (!('serviceWorker' in navigator) || !('PushManager' in window) || typeof Notification === 'undefined') {
      state = this.isIos && !this.runningInstalled() ? 'needs-install' : 'unsupported';
    } else if (Notification.permission === 'denied') {
      state = 'blocked';
    } else {
      const reg = await this.worker();
      const sub = reg ? await reg.pushManager.getSubscription().catch(() => null) : null;
      state = sub && Notification.permission === 'granted' ? 'on' : 'off';
    }
    this.pushState.set(state);
    return state;
  }

  /** Asks for permission, subscribes this device and tells the server. Returns a message for the user. */
  async enablePush(): Promise<string> {
    const reg = await this.worker();
    if (!reg || !('PushManager' in window)) return this.isIos ? 'On iPhone, add the app to your Home Screen first, then open it from there.' : "This browser can't get alerts while closed.";
    const perm = Notification.permission === 'granted' ? 'granted' : await Notification.requestPermission();
    if (perm !== 'granted') { await this.refreshPushState(); return 'Alerts are blocked. Allow notifications for this site in the browser settings.'; }
    try {
      const res: any = await firstValueFrom(this.http.get(`${this.API}/public-key`));
      const key = urlB64ToBytes(res?.data?.publicKey ?? '');
      let sub = await reg.pushManager.getSubscription();
      // A subscription made with another key can't be used: replace it.
      if (sub && !sameKey(sub.options?.applicationServerKey ?? null, key)) { await sub.unsubscribe(); sub = null; }
      sub ??= await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: key as BufferSource });
      const json = sub.toJSON();
      await firstValueFrom(this.http.post(`${this.API}/subscriptions`, { endpoint: json.endpoint, keys: json.keys, device: deviceName() }));
      await this.refreshPushState();
      return 'Alerts are on for this device.';
    } catch (e: any) {
      await this.refreshPushState();
      return e?.error?.message || "Couldn't turn on alerts for this device. Try again.";
    }
  }

  async disablePush(): Promise<string> {
    const reg = await this.worker();
    const sub = reg ? await reg.pushManager.getSubscription() : null;
    if (sub) {
      try { await firstValueFrom(this.http.request('DELETE', `${this.API}/subscriptions`, { body: { endpoint: sub.endpoint } })); } catch {}
      await sub.unsubscribe().catch(() => false);
    }
    await this.refreshPushState();
    return 'Alerts are off for this device.';
  }

  async sendTest(): Promise<string> {
    try {
      const res: any = await firstValueFrom(this.http.post(`${this.API}/test`, {}));
      return res?.message || 'Test alert sent.';
    } catch (e: any) {
      return e?.error?.message || "Couldn't send a test alert.";
    }
  }
}

export function urlB64ToBytes(b64: string): Uint8Array {
  const pad = '='.repeat((4 - (b64.length % 4)) % 4);
  const raw = atob((b64 + pad).replace(/-/g, '+').replace(/_/g, '/'));
  return Uint8Array.from(raw, c => c.charCodeAt(0));
}

function sameKey(a: ArrayBuffer | null, b: Uint8Array): boolean {
  if (!a) return false;
  const x = new Uint8Array(a);
  return x.length === b.length && x.every((v, i) => v === b[i]);
}

/** "Chrome on Android", so the user can tell devices apart. */
export function deviceName(ua = navigator.userAgent): string {
  const browser = /Edg\//.test(ua) ? 'Edge' : /SamsungBrowser/.test(ua) ? 'Samsung Internet' : /OPR\//.test(ua) ? 'Opera'
    : /Firefox\//.test(ua) ? 'Firefox' : /Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : 'Browser';
  const os = /Android/.test(ua) ? 'Android' : /iPhone|iPad|iPod/.test(ua) ? 'iPhone' : /Windows/.test(ua) ? 'Windows'
    : /Mac OS X/.test(ua) ? 'Mac' : /Linux/.test(ua) ? 'Linux' : 'device';
  return `${browser} on ${os}`;
}
