import { Injectable, signal } from '@angular/core';

export type Theme = 'dark' | 'light';

const STORAGE_KEY = 'tv_theme';

/**
 * Dark or light colours for the whole app. The palettes live in styles.scss as
 * --tv-* variables; this only switches data-theme on <html> and remembers the choice.
 */
@Injectable({ providedIn: 'root' })
export class ThemeService {
  readonly theme = signal<Theme>(ThemeService.stored());

  constructor() { applyTheme(this.theme()); }

  toggle(): void { this.set(this.theme() === 'dark' ? 'light' : 'dark'); }

  set(theme: Theme): void {
    this.theme.set(theme);
    try { localStorage.setItem(STORAGE_KEY, theme); } catch { /* private mode: still switches for this visit */ }
    applyTheme(theme);
  }

  /** Dark unless the user chose light before. */
  static stored(): Theme {
    try { return localStorage.getItem(STORAGE_KEY) === 'light' ? 'light' : 'dark'; } catch { return 'dark'; }
  }
}

function applyTheme(theme: Theme): void {
  if (typeof document === 'undefined') return;
  document.documentElement.setAttribute('data-theme', theme);
}

/** Dark-theme values, used when a variable can't be read (tests, no DOM). */
const FALLBACK: Record<string, string> = {
  'tv-bg-0': '#080C18', 'tv-bg-1': '#0F1525', 'tv-bg-2': '#141B2D', 'tv-bg-3': '#1A2340',
  'tv-line': '#1E2D4A', 'tv-line-2': '#2A3F6A',
  'tv-text-1': '#E8EDF5', 'tv-text-2': '#A3AFC8', 'tv-text-3': '#7D8AA8',
};

/**
 * The current value of a theme colour, for code that can't use CSS variables
 * (the chart library draws on a canvas and needs a real colour).
 */
export function cssColor(name: string): string {
  if (typeof document !== 'undefined') {
    const v = getComputedStyle(document.documentElement).getPropertyValue('--' + name).trim();
    if (v) return v;
  }
  return FALLBACK[name] ?? '#000000';
}

/** Background, text, grid and border colours for a chart, from the current theme. */
export function chartTheme(background: 'tv-bg-0' | 'tv-bg-1' = 'tv-bg-0') {
  const line = cssColor('tv-line'), grid = cssColor('tv-bg-3'), cross = cssColor('tv-line-2');
  return {
    layout: { background: { color: cssColor(background) }, textColor: cssColor('tv-text-2') },
    grid: { vertLines: { color: grid }, horzLines: { color: grid } },
    crosshair: { vertLine: { color: cross }, horzLine: { color: cross } },
    rightPriceScale: { borderColor: line },
    timeScale: { borderColor: line },
  };
}
