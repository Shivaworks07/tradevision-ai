/** What goes on a shared call picture. Prices arrive already formatted in the user's currency. */
export interface ShareCardData {
  symbol: string;
  name: string;
  signal: string;
  direction: 'LONG' | 'SHORT' | 'WAIT';
  confidence: number;
  timeframe: string;
  entry: string; stopLoss: string; target1: string; target2: string; target3: string;
  rr: string;
  when: Date;
}

export const CARD_W = 1200, CARD_H = 630;

/** Draws the call as a 1200×630 picture (the size chat apps preview well). */
export function drawShareCard(ctx: CanvasRenderingContext2D, d: ShareCardData): void {
  const up = d.direction === 'LONG', down = d.direction === 'SHORT';
  const accent = up ? '#00E38C' : down ? '#FF4D6A' : '#FFB800';
  const g = ctx.createLinearGradient(0, 0, CARD_W, CARD_H);
  g.addColorStop(0, '#0B1120'); g.addColorStop(1, '#141C33');
  ctx.fillStyle = g; ctx.fillRect(0, 0, CARD_W, CARD_H);
  ctx.fillStyle = accent; ctx.fillRect(0, 0, 12, CARD_H);

  const font = (w: number, px: number, mono = false) =>
    `${w} ${px}px ${mono ? "'JetBrains Mono', ui-monospace, monospace" : "'Space Grotesk', system-ui, -apple-system, 'Segoe UI', sans-serif"}`;
  ctx.textBaseline = 'alphabetic';

  // Brand
  ctx.fillStyle = '#22D3EE'; ctx.font = font(700, 26);
  ctx.fillText('⚡ TradeVision 360', 60, 70);
  ctx.fillStyle = '#7C8BA8'; ctx.font = font(500, 22); ctx.textAlign = 'right';
  ctx.fillText(d.when.toLocaleString('en-IN', { day: 'numeric', month: 'short', year: 'numeric', hour: 'numeric', minute: '2-digit',
    hour12: true, timeZone: 'Asia/Kolkata' }) + ' IST', CARD_W - 60, 70);
  ctx.textAlign = 'left';

  // Symbol and name
  ctx.fillStyle = '#F1F5F9'; ctx.font = font(800, 76, true);
  ctx.fillText(fit(ctx, d.symbol, 640), 60, 175);
  ctx.fillStyle = '#94A3B8'; ctx.font = font(500, 26);
  ctx.fillText(fit(ctx, `${d.name} · ${d.timeframe}`, 640), 62, 218);

  // Signal pill and confidence
  ctx.font = font(800, 40);
  const label = d.signal;
  const pw = ctx.measureText(label).width + 56;
  const px = CARD_W - 60 - pw;
  roundRect(ctx, px, 112, pw, 72, 36);
  ctx.fillStyle = hexA(accent, 0.16); ctx.fill();
  ctx.strokeStyle = accent; ctx.lineWidth = 3; ctx.stroke();
  ctx.fillStyle = accent; ctx.fillText(label, px + 28, 162);
  ctx.fillStyle = '#CBD5E1'; ctx.font = font(600, 26); ctx.textAlign = 'right';
  ctx.fillText(`${Math.round(d.confidence)}% confidence`, CARD_W - 60, 222);
  ctx.textAlign = 'left';

  // Levels
  const cells: [string, string, string][] = d.direction === 'WAIT'
    ? [['Price', d.entry, '#22D3EE']]
    : [['Entry', d.entry, '#22D3EE'], ['Stop-loss', d.stopLoss, '#FF4D6A'], ['Target 1', d.target1, '#00E38C'],
       ['Target 2', d.target2, '#00E38C'], ['Target 3', d.target3, '#00E38C'], ['Reward : risk', d.rr, '#B79CFF']];
  const cols = 3, cw = (CARD_W - 120 - 2 * 24) / cols, ch = 118;
  cells.forEach(([k, v, color], i) => {
    const x = 60 + (i % cols) * (cw + 24), y = 262 + Math.floor(i / cols) * (ch + 20);
    roundRect(ctx, x, y, cw, ch, 16);
    ctx.fillStyle = 'rgba(255,255,255,0.04)'; ctx.fill();
    ctx.strokeStyle = 'rgba(255,255,255,0.08)'; ctx.lineWidth = 2; ctx.stroke();
    ctx.fillStyle = '#7C8BA8'; ctx.font = font(600, 22); ctx.fillText(k.toUpperCase(), x + 24, y + 40);
    ctx.fillStyle = color; ctx.font = font(800, 38, true); ctx.fillText(fit(ctx, v || '—', cw - 48), x + 24, y + 92);
  });
  if (d.direction === 'WAIT') {
    ctx.fillStyle = '#CBD5E1'; ctx.font = font(500, 28);
    ctx.fillText('No clear trade right now: the signals disagree.', 60 + cw + 48, 335);
  }

  // Footer
  ctx.fillStyle = '#64748B'; ctx.font = font(500, 20);
  ctx.fillText('Educational only. Not financial advice. · tradevision360.in', 60, CARD_H - 40);
}

/** Makes the picture and shares it (phones), or downloads it (computers). Returns what happened. */
export async function shareCallPicture(d: ShareCardData): Promise<'shared' | 'downloaded' | 'cancelled'> {
  const canvas = document.createElement('canvas');
  canvas.width = CARD_W; canvas.height = CARD_H;
  const ctx = canvas.getContext('2d');
  if (!ctx) throw new Error('No canvas');
  drawShareCard(ctx, d);
  const blob: Blob | null = await new Promise(res => canvas.toBlob(res, 'image/png'));
  if (!blob) throw new Error('No picture');
  const fileName = `tradevision-${d.symbol.replace(/[^A-Za-z0-9]+/g, '-')}-${d.signal.replace(/\s+/g, '-').toLowerCase()}.png`;
  const file = new File([blob], fileName, { type: 'image/png' });
  const nav = navigator as Navigator & { canShare?: (d: ShareData) => boolean };
  if (nav.share && nav.canShare?.({ files: [file] })) {
    try {
      await nav.share({ files: [file], title: `${d.symbol} ${d.signal}`, text: `${d.symbol}: ${d.signal} (${Math.round(d.confidence)}%) on TradeVision 360` });
      return 'shared';
    } catch (e: any) {
      if (e?.name === 'AbortError') return 'cancelled';
    }
  }
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url; a.download = fileName;
  document.body.appendChild(a); a.click(); a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
  return 'downloaded';
}

/** Shortens text with "…" to fit a width. */
function fit(ctx: CanvasRenderingContext2D, s: string, max: number): string {
  if (ctx.measureText(s).width <= max) return s;
  let t = s;
  while (t.length > 1 && ctx.measureText(t + '…').width > max) t = t.slice(0, -1);
  return t + '…';
}

function roundRect(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, r: number) {
  ctx.beginPath();
  ctx.moveTo(x + r, y);
  ctx.arcTo(x + w, y, x + w, y + h, r);
  ctx.arcTo(x + w, y + h, x, y + h, r);
  ctx.arcTo(x, y + h, x, y, r);
  ctx.arcTo(x, y, x + w, y, r);
  ctx.closePath();
}

function hexA(hex: string, a: number): string {
  const n = parseInt(hex.slice(1), 16);
  return `rgba(${(n >> 16) & 255},${(n >> 8) & 255},${n & 255},${a})`;
}
