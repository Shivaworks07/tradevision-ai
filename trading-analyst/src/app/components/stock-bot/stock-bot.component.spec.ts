import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { Observable, of, throwError } from 'rxjs';
import { StockBotComponent } from './stock-bot.component';
import { StockBotService, StockBotView } from '../../services/stock-bot.service';
import { LiveDataService, StockPrice } from '../../services/live-data.service';
import { BrokerService } from '../../services/broker.service';
import { MarketHoursService } from '../../services/market-hours.service';

describe('StockBotComponent', () => {
  let fixture: ComponentFixture<StockBotComponent>;
  let comp: StockBotComponent;
  let api: jasmine.SpyObj<StockBotService>;
  let stockPrices: jasmine.Spy<(symbols: string[]) => Observable<Record<string, StockPrice>>>;
  let nseOpen = true;
  let broker: jasmine.SpyObj<BrokerService>;

  beforeEach(() => { broker = jasmine.createSpyObj('BrokerService', ['profile', 'saveWeeklyReport']); broker.profile.and.returnValue(of({ success: true, data: {} })); nseOpen = true; stockPrices = jasmine.createSpy('stockPrices').and.returnValue(of({})); });

  const baseView = (over: Partial<StockBotView> = {}): StockBotView => ({
    broker: 'ANGEL_ONE', connected: false, live: false, botEnabled: false,
    maxPerTradeInr: 5000, maxOpenTrades: 3, minConfidence: 70, dailyLossLimitInr: 2000, watchList: 'STARRED', scanSize: 100,
    marketOpen: true, trades: [], summary: { open: 0, closed: 0, wins: 0, pnl: 0, winRate: null }, ...over,
  });

  function create(view: StockBotView) {
    api = jasmine.createSpyObj('StockBotService', ['view', 'connect', 'test', 'saveSettings', 'disconnect', 'close', 'markChecked', 'requestLiveOtp']);
    api.view.and.returnValue(of(view));
    TestBed.configureTestingModule({
      imports: [StockBotComponent],
      providers: [provideRouter([]), { provide: StockBotService, useValue: api },
        { provide: LiveDataService, useValue: { stockPrices } },
        { provide: BrokerService, useValue: broker },
        { provide: MarketHoursService, useValue: { nse: () => ({ open: nseOpen }) } }],
    });
    fixture = TestBed.createComponent(StockBotComponent);
    comp = fixture.componentInstance;
    fixture.detectChanges();
  }

  afterEach(() => fixture?.destroy());

  it("lists the last run's checks, each with its BLOCK or SKIP mark", () => {
    create(baseView({ lastRunAt: '2026-12-21T05:30:00Z', lastRunNote: 'Daily loss limit reached.', lastRunChecks: [
      { level: 'BLOCK', text: 'Daily loss limit reached; no new buys today.' },
      { level: 'SKIP', text: '1 buy call under your 70% confidence: TCS 65%.' },
      { level: 'INFO', text: 'Checked 4 starred stocks; no new buys.' },
    ] }));
    const items = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('.sb-check'));
    expect(items.map(i => i.textContent!.replace(/\s+/g, ' ').trim())).toEqual([
      'BLOCK: Daily loss limit reached; no new buys today.',
      'SKIP: 1 buy call under your 70% confidence: TCS 65%.',
      'Checked 4 starred stocks; no new buys.',
    ]);
    expect(items[0].classList).toContain('lvl-block');
  });

  it("keeps the day's earlier reasons, with their times", () => {
    create(baseView({ lastRunAt: '2026-12-23T09:25:00Z', lastRunNote: '', dayLogDate: '2026-12-23', dayLog: [
      { level: 'BLOCK', text: 'Intraday: Only 38% of Nifty 100 stocks trade above today\'s opening price.', firstAt: '2026-12-23T04:15:00Z', lastAt: '2026-12-23T05:30:00Z', runs: 6 },
      { level: 'INFO', text: 'Intraday: no new breakout buys after 11:15 AM.', firstAt: '2026-12-23T05:45:00Z', lastAt: '2026-12-23T05:45:00Z', runs: 1 },
    ] }));
    const el = (fixture.nativeElement as HTMLElement).querySelector('.sb-day')!;
    const text = (x: Element) => x.textContent!.replace(/\s+/g, ' ').trim();
    expect(text(el.querySelector('summary')!)).toBe('All reasons on 23 Dec (2)');
    expect(Array.from(el.querySelectorAll('.sb-check'), text)).toEqual([
      "BLOCK: Intraday: Only 38% of Nifty 100 stocks trade above today's opening price. 9:45 am to 11:00 am, 6 runs",
      'Intraday: no new breakout buys after 11:15 AM. 11:15 am',
    ]);
  });

  it('falls back to the one-line note for a run saved before checks existed', () => {
    create(baseView({ lastRunAt: '2026-12-21T05:30:00Z', lastRunNote: 'Checked 2 starred stocks; no new buys.' }));
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('Checked 2 starred stocks; no new buys.');
  });

  it('shows the connect form until Angel One is connected, and live mode is locked', () => {
    create(baseView());
    const el: HTMLElement = fixture.nativeElement;
    expect(el.textContent).toContain('Paper mode works without an account');
    const live = el.querySelector('input[type=radio][value=LIVE]') as HTMLInputElement;
    expect(live.disabled).toBeTrue();
  });

  it('clears the PIN, key and secret after connecting', () => {
    create(baseView());
    api.connect.and.returnValue(of({ success: true, message: 'Angel One connected.', data: baseView({ connected: true, clientCode: 'A123', keyHint: 'ab12' }) }));
    comp.clientCode = 'A123'; comp.pin = '1234'; comp.apiKey = 'key'; comp.totpSecret = 'SECRET';
    comp.connect();
    expect(api.connect).toHaveBeenCalledWith({ clientCode: 'A123', apiKey: 'key', pin: '1234', totpSecret: 'SECRET' });
    expect([comp.pin, comp.apiKey, comp.totpSecret]).toEqual(['', '', '']);
    expect(comp.message()?.type).toBe('ok');
  });

  it('shows Angel One\'s refusal and clears the PIN', () => {
    create(baseView());
    api.connect.and.returnValue(throwError(() => ({ error: { message: 'Angel One refused the sign-in: Invalid totp' } })));
    comp.clientCode = 'A123'; comp.pin = '1234'; comp.apiKey = 'key'; comp.totpSecret = 'SECRET';
    comp.connect();
    expect(comp.message()).toEqual({ type: 'error', text: 'Angel One refused the sign-in: Invalid totp' });
    expect(comp.pin).toBe('');
  });

  it('asks for the PIN and the emailed code before switching to live, and sends them only then', () => {
    create(baseView({ connected: true }));
    api.saveSettings.and.returnValue(of({ success: true, message: 'Saved.', data: baseView({ connected: true, live: true }) }));
    api.requestLiveOtp.and.returnValue(of({ success: true, message: 'We sent a code to your email.', data: null }));
    comp.mode = 'LIVE';
    comp.save();
    expect(api.saveSettings).not.toHaveBeenCalled();
    expect(comp.message()?.text).toContain('PIN');

    comp.livePin = '1234';
    comp.save();
    expect(api.saveSettings).not.toHaveBeenCalled();
    expect(comp.message()?.text).toContain('Send code');

    comp.sendLiveCode();
    expect(api.requestLiveOtp).toHaveBeenCalled();
    expect(comp.codeSent()).toBeTrue();
    comp.liveOtp = ' 482913 ';
    comp.save();
    expect(api.saveSettings).toHaveBeenCalledWith(jasmine.objectContaining({ live: true, pin: '1234', otp: '482913' }));

    api.saveSettings.calls.reset();
    comp.save();   // already live now: no PIN or code sent again
    expect(api.saveSettings.calls.mostRecent().args[0].pin).toBeUndefined();
    expect(api.saveSettings.calls.mostRecent().args[0].otp).toBeUndefined();
  });

  it('sends the Nifty 100 choice and tags trades the scan found', () => {
    create(baseView({ trades: [{ id: 't1', live: false, symbol: 'INFY', quantity: 3, entryPrice: 1500, entryConfirmed: true,
      stopLoss: 1425, target: 1575, confidence: 88, signal: 'BUY', source: 'NIFTY100', status: 'OPEN', openedAt: '2026-12-21T05:30:00Z' }] }));
    const el: HTMLElement = fixture.nativeElement;
    expect(el.querySelector('.sb-tag.scan')?.textContent).toContain('Scan');
    api.saveSettings.and.returnValue(of({ success: true, message: 'Saved.', data: baseView({ watchList: 'STARRED_NIFTY100' }) }));
    (el.querySelector('input[name=sb-watch][value=STARRED_NIFTY100]') as HTMLInputElement).click();
    fixture.detectChanges();
    expect(el.textContent).toContain('Nifty 100 every 15');
    comp.save();
    expect(api.saveSettings).toHaveBeenCalledWith(jasmine.objectContaining({ watchList: 'STARRED_NIFTY100' }));
  });

  it('shows the market filters as saved and sends them back on save, all off by default', () => {
    create(baseView({ connected: true, niftyTrendFilter: true, eventDayPause: true }));
    const el: HTMLElement = fixture.nativeElement;
    expect(el.querySelector('input[name=liquidityFilter]')).toBeTruthy();
    expect(el.textContent).toContain('Pause on RBI policy days');
    expect(comp.niftyTrendFilter).toBeTrue();
    expect(comp.strengthFilter).toBeFalse();
    api.saveSettings.and.returnValue(of({ success: true, message: 'Saved.', data: baseView({ connected: true }) }));
    comp.liquidityFilter = true;
    comp.save();
    expect(api.saveSettings).toHaveBeenCalledWith(jasmine.objectContaining({
      niftyTrendFilter: true, strengthFilter: false, liquidityFilter: true, eventDayPause: true, skipLosingSetups: false,
    }));
    expect(el.textContent).toContain('Skip setups losing lately');
    expect(comp.liquidityFilter).toBeFalse();   // the server's answer is applied
  });

  it('shows swing and intraday as separate styles with their own limits, and sends both on save', () => {
    create(baseView({ connected: true, swingEnabled: true, intradayEnabled: true, intradayInterval: '5m',
      intradayMaxPerTradeInr: 3000, intradayMaxOpenTrades: 4, intradayMinConfidence: 60,
      intradayLastBuy: '14:45', squareOffAt: '15:15', maxOpenTradesLimit: 15 }));
    const el: HTMLElement = fixture.nativeElement;
    expect(el.textContent).toContain('Swing trades');
    expect(el.textContent).toContain('Intraday trades');
    expect(el.textContent).toContain('always sold from 3:15 PM');
    expect(el.querySelector('input[name=intradayMaxPerTradeInr]')).toBeTruthy();
    expect(el.querySelector('input[name=maxOpenTrades]')!.getAttribute('max')).toBe('15');
    expect(comp.intradayInterval).toBe('5m');

    api.saveSettings.and.returnValue(of({ success: true, message: 'Saved.', data: baseView({ connected: true }) }));
    comp.swingEnabled = false;
    comp.save();
    expect(api.saveSettings).toHaveBeenCalledWith(jasmine.objectContaining({
      swingEnabled: false, intradayEnabled: true, intradayInterval: '5m',
      intradayMaxPerTradeInr: 3000, intradayMaxOpenTrades: 4, intradayMinConfidence: 60,
    }));
    // An account saved before styles existed trades swing only.
    expect(comp.swingEnabled).toBeTrue();
    expect(comp.intradayEnabled).toBeFalse();
  });

  it('lets intraday pick breakouts or buy calls, with its market checks, and sends them on save', () => {
    create(baseView({ connected: true, intradayEnabled: true, intradayEntry: 'BREAKOUT', intradayBreadthFilter: true,
      intradayVwapFilter: false, intradayHourTrendFilter: true, breakoutLastBuy: '11:15', intradayLastBuy: '14:45' }));
    const el: HTMLElement = fixture.nativeElement;
    expect(el.textContent).toContain('Opening-range breakouts');
    expect(el.textContent).toContain('Intraday is for practice');
    expect(el.textContent).toContain('Bought from 9:30 AM to 11:15 AM');
    expect(el.querySelector('input[name=intradayMinConfidence]')).toBeNull();   // breakouts have no confidence score
    expect(comp.intradayVwapFilter).toBeFalse();
    expect(comp.intradayHourTrendFilter).toBeTrue();

    comp.intradayEntry = 'SIGNAL';
    fixture.detectChanges();
    expect(el.querySelector('input[name=intradayMinConfidence]')).toBeTruthy();
    expect(el.textContent).toContain('Bought from 9:30 AM to 2:45 PM');

    api.saveSettings.and.returnValue(of({ success: true, message: 'Saved.', data: baseView({ connected: true }) }));
    comp.save();
    expect(api.saveSettings).toHaveBeenCalledWith(jasmine.objectContaining({
      intradayEntry: 'SIGNAL', intradayBreadthFilter: true, intradayVwapFilter: false, intradayHourTrendFilter: true,
    }));
    // An older account without the new settings gets the tested defaults.
    expect(comp.intradayEntry).toBe('BREAKOUT');
    expect(comp.intradayBreadthFilter).toBeTrue();
  });

  it('shows the result after charges, overall and for each closed trade', () => {
    create(baseView({
      connected: true,
      summary: { open: 0, closed: 1, wins: 1, pnl: 20, winRate: 100, charges: 28.4, netPnl: -8.4, netWins: 0 },
      tradeCharges: { b1: 28.4 },
      trades: [
        { id: 'b1', live: false, style: 'INTRADAY', interval: '15m', setup: 'BREAKOUT', symbol: 'SBIN', quantity: 49, entryPrice: 102,
          entryConfirmed: true, stopLoss: 100.2, target: 105.6, confidence: 0, signal: 'Opening-range breakout above 101.00 on 3.0x volume',
          status: 'CLOSED', exitReason: 'SQUARE_OFF', exitPrice: 102.41, pnl: 20, openedAt: '2026-12-21T04:35:00Z' },
      ],
    }));
    const text = (fixture.nativeElement as HTMLElement).textContent!;
    expect(text).toContain('P&L after charges');
    expect(text).toContain('Charges (est.)');
    expect(text).toContain('after charges');
    expect(text).toContain('Opening-range breakout above 101.00 on 3.0x volume');
    expect(text).not.toContain('volume 0%');
    expect(comp.netPnl(comp.view()!.trades[0])).toBeCloseTo(-8.4, 5);
  });

  it('warns that intraday is paper only while live is chosen', () => {
    create(baseView({ connected: true, live: true, intradayEnabled: true }));
    expect(fixture.nativeElement.textContent).toContain('Intraday runs in paper mode only for now');
  });

  it('tags each trade with its style and says when an intraday trade was sold before the close', () => {
    create(baseView({
      connected: true,
      summaryByStyle: { SWING: { open: 1, closed: 0, wins: 0, pnl: 0, winRate: null }, INTRADAY: { open: 0, closed: 1, wins: 1, pnl: 12, winRate: 100 } },
      trades: [
        { id: 'i1', live: false, style: 'INTRADAY', interval: '15m', symbol: 'SBIN', quantity: 6, entryPrice: 800, entryConfirmed: true,
          stopLoss: 795, target: 812, confidence: 68, signal: 'BUY', status: 'CLOSED', exitReason: 'SQUARE_OFF', exitPrice: 802, pnl: 12,
          openedAt: '2026-12-21T05:30:00Z' },
        { id: 's1', live: false, symbol: 'TCS', quantity: 1, entryPrice: 3500, entryConfirmed: true, stopLoss: 3400, target: 3600,
          confidence: 76, signal: 'BUY', status: 'OPEN', openedAt: '2026-12-21T06:00:00Z' },
      ],
    }));
    const rows = fixture.nativeElement.querySelectorAll('tbody tr');
    expect(rows[0].textContent).toContain('Swing');   // the open trade is listed first
    expect(rows[1].textContent).toContain('Intraday 15m');
    expect(rows[1].textContent).toContain('Sold before close');
    expect(fixture.nativeElement.querySelector('.sb-by-style').textContent).toContain('Intraday');
  });

  const monthlyTrade = (id: string, symbol: string, over: object = {}) => ({ id, live: false, style: 'MONTHLY' as const, interval: '1d', symbol,
    quantity: 10, entryPrice: 1000, entryConfirmed: true, stopLoss: 0, target: 0, confidence: 0, signal: "Model's no. 3", source: 'MODEL' as const,
    status: 'OPEN' as const, openedAt: '2026-12-30T04:05:00Z', ...over });
  const none = { open: 0, closed: 0, wins: 0, pnl: 0, winRate: null };

  it('shows monthly picks without a stop or target, with their own result, and lists one style at a time', () => {
    stockPrices.and.returnValue(of({ GLAND: { price: 1050, changePct: 1, time: Date.now() }, NYKAA: { price: 990, changePct: -1, time: Date.now() }, TCS: { price: 3500, changePct: 0, time: Date.now() } }));
    create(baseView({
      summaryByStyle: { SWING: { ...none, open: 1 }, INTRADAY: none, MONTHLY: { open: 2, closed: 1, wins: 1, pnl: 300, winRate: 100, netPnl: 210 } },
      trades: [
        monthlyTrade('m1', 'GLAND'), monthlyTrade('m2', 'NYKAA', { leaving: true }),
        monthlyTrade('m3', 'SBC', { status: 'CLOSED', exitReason: 'REPICK', exitPrice: 1030, pnl: 300 }),
        { id: 's1', live: false, symbol: 'TCS', quantity: 1, entryPrice: 3500, entryConfirmed: true, stopLoss: 3400, target: 3600,
          confidence: 76, signal: 'BUY', status: 'OPEN', openedAt: '2026-12-21T06:00:00Z' },
      ],
    }));
    const el: HTMLElement = fixture.nativeElement;
    const text = (x: Element) => x.textContent!.replace(/\s+/g, ' ').trim();
    const rows = () => Array.from(el.querySelectorAll('tbody tr'), text);
    expect(rows()[0]).toMatch(/^GLAND ?Paper ?Monthly.*Model's no\. 3 ?10 ?₹1,000 ?₹1,050.*None ?None ?\+₹500/);
    expect(rows()[1]).toContain('Selling next');
    expect(rows()[3]).toContain('Dropped by the model');
    expect(Array.from(el.querySelectorAll('.sb-by-style li'), text)).toEqual([
      'Swing 1 open (₹0 now) · 0 closed', 'Monthly 2 open (+₹400 now) · 1 closed · win rate 100% · +₹210 after charges']);

    const filter = Array.from(el.querySelectorAll<HTMLButtonElement>('.sb-filter button'));
    expect(filter.map(text)).toEqual(['All 4', 'Swing 1', 'Monthly 3']);
    filter[2].click();
    fixture.detectChanges();
    expect(rows().length).toBe(3);
    expect(filter[2].getAttribute('aria-pressed')).toBe('true');
  });

  it('says where the monthly picks stand and sends their settings', () => {
    create(baseView({ botEnabled: true, monthlyEnabled: true, monthlyPerStockInr: 15000, monthlyStocks: 20, monthlyPickedOn: '2026-12-29', monthlyNextPickIn: 1, monthlyToBuy: ['NYKAA'] }));
    const el: HTMLElement = fixture.nativeElement;
    expect(el.querySelector('.sb-monthly-now')!.textContent).toBe('Picked from the close on 29 Dec. Picks again in 1 trading day. Still trying to buy today: NYKAA.');
    expect(el.textContent).toContain('₹3,00,000 of practice money for 20 stocks');
    expect(comp.monthlyStatus(baseView({ botEnabled: true, monthlyEnabled: true, monthlyNextPickIn: 0 }))).toContain('from 9:30 AM on the next trading day');
    expect(comp.monthlyStatus(baseView({ monthlyEnabled: true }))).toContain('Turn the bot on');
    api.saveSettings.and.returnValue(of({ success: true, message: 'Saved.', data: baseView() }));
    comp.save();
    expect(api.saveSettings).toHaveBeenCalledWith(jasmine.objectContaining({ monthlyEnabled: true, monthlyPerStockInr: 15000 }));
  });

  it('warns that monthly picks are paper only while live is chosen', () => {
    create(baseView({ connected: true, live: true, monthlyEnabled: true }));
    expect(fixture.nativeElement.textContent).toContain('Monthly picks run in paper mode only for now');
  });

  it('lists trades with their outcome and P&L', () => {
    create(baseView({
      connected: true,
      summary: { open: 1, closed: 1, wins: 1, pnl: 105, winRate: 100 },
      trades: [
        { id: 't1', live: true, symbol: 'SBIN', quantity: 3, entryPrice: 800, entryConfirmed: true, stopLoss: 780, target: 830,
          confidence: 80, signal: 'BUY', status: 'CLOSED', exitReason: 'TARGET', exitPrice: 835, pnl: 105, openedAt: '2026-12-21T05:30:00Z' },
        { id: 't2', live: false, symbol: 'TCS', quantity: 1, entryPrice: 3500, entryConfirmed: true, stopLoss: 3400, target: 3600,
          confidence: 76, signal: 'BUY', status: 'OPEN', openedAt: '2026-12-21T06:00:00Z' },
      ],
    }));
    const rows = fixture.nativeElement.querySelectorAll('tbody tr');
    expect(rows.length).toBe(2);
    expect(rows[0].textContent).toContain('Sell now');   // the open trade is listed first
    expect(rows[1].textContent).toContain('Target hit');
    expect(rows[1].textContent).toContain('+₹105');
    expect(comp.statusLabel({ ...comp.view()!.trades[0], status: 'OPEN', entryConfirmed: false })).toBe('Buying');
  });

  it('shows buys and sells still waiting for Angel One, and offers no Sell now for them', () => {
    const t = { live: true, symbol: 'SBIN', quantity: 0, entryPrice: 800, entryConfirmed: false, stopLoss: 780, target: 830,
      confidence: 80, signal: 'BUY', openedAt: '2026-12-21T05:30:00Z' };
    create(baseView({ connected: true, live: true, trades: [
      { ...t, id: 'p', status: 'PENDING' }, { ...t, id: 'c', status: 'CLOSING', quantity: 3, entryConfirmed: true },
    ] }));
    const rows = fixture.nativeElement.querySelectorAll('tbody tr');
    expect(rows[0].textContent).toContain('Buying');
    expect(rows[1].textContent).toContain('Selling');
    expect(fixture.nativeElement.textContent).not.toContain('Sell now');
  });

  it('flags a trade the bot could not settle and lets you mark it checked', () => {
    create(baseView({ connected: true, live: true, trades: [{ id: 'r', live: true, symbol: 'SBIN', quantity: 3, entryPrice: 800,
      entryConfirmed: true, stopLoss: 780, target: 830, confidence: 80, signal: 'BUY', status: 'OPEN', needsReview: true,
      note: 'Needs your check: no order was found', openedAt: '2026-12-21T05:30:00Z' }] }));
    const el: HTMLElement = fixture.nativeElement;
    expect(el.querySelector('.sb-status')?.textContent).toContain('Check needed');
    expect(el.textContent).not.toContain('Sell now');
    spyOn(window, 'confirm').and.returnValue(true);
    api.markChecked.and.returnValue(of({ success: true, message: 'Marked as checked.', data: baseView({ connected: true }) }));
    (Array.from(el.querySelectorAll('button')).find(b => b.textContent?.includes('Mark checked')) as HTMLButtonElement).click();
    expect(api.markChecked).toHaveBeenCalledWith('r');
  });

  it('shows when the kill switch halted the bot and marks an estimated exit price', () => {
    create(baseView({ connected: true, haltedAt: '2026-12-21T06:00:00Z', haltReason: 'Kill switch', trades: [{ id: 'g', live: true,
      symbol: 'SBIN', quantity: 0, entryPrice: 800, entryConfirmed: true, stopLoss: 780, target: 830, confidence: 80, signal: 'BUY',
      status: 'CLOSED', exitReason: 'BROKER_STOP', exitPrice: 780, exitPriceEstimated: true, pnl: -60, openedAt: '2026-12-21T05:30:00Z' }] }));
    const el: HTMLElement = fixture.nativeElement;
    expect(el.querySelector('.sb-chip.halt')?.textContent).toContain('Halted');
    expect(el.textContent).toContain('makes no new buys');
    expect(el.querySelector('.sb-est')).not.toBeNull();
  });

  it('turns the weekly report on, and back off when the server refuses', () => {
    create(baseView());
    const box = fixture.nativeElement.querySelector('input[name=weeklyReport]') as HTMLInputElement;
    broker.saveWeeklyReport.and.returnValue(of({ success: true, message: 'Weekly bot report turned on.' }));
    box.click();
    expect(broker.saveWeeklyReport).toHaveBeenCalledOnceWith(true);
    expect(comp.weeklyReport()).toBeTrue();
    broker.saveWeeklyReport.and.returnValue(throwError(() => ({ error: { message: 'No.' } })));
    comp.saveWeeklyReport(false);
    expect(comp.weeklyReport()).toBeTrue();
    expect(comp.message()).toEqual({ type: 'error', text: 'No.' });
  });

  describe('live prices', () => {
    const trade = (over: object) => ({ id: 'a', live: false, symbol: 'INFY', quantity: 4, entryPrice: 1000, entryConfirmed: true,
      stopLoss: 950, target: 1100, confidence: 80, signal: 'BUY', status: 'OPEN', openedAt: '2026-12-21T05:30:00Z', ...over }) as any;
    const price = (p: number, changePct: number | null = 1.5) => ({ price: p, changePct, time: Date.parse('2026-12-22T10:00:00Z') });
    const cells = (row = 0) => Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('.sb-table tbody tr')[row].querySelectorAll('td'))
      .map(c => Array.from(c.childNodes).filter(n => n.nodeType !== Node.COMMENT_NODE).map(n => (n.textContent ?? '').replace(/\s+/g, ' ').trim()).filter(Boolean).join(' '));
    const tile = () => (fixture.nativeElement as HTMLElement).querySelector('.sb-tile')!.textContent!.replace(/\s+/g, ' ').trim();

    it('lists open trades first with the live price, the distance to stop and target, and the profit so far', () => {
      stockPrices.and.returnValue(of({ INFY: price(1020) }));
      create(baseView({ trades: [trade({ id: 'b', symbol: 'TCS', status: 'CLOSED', quantity: 0, soldQuantity: 4, exitPrice: 1100, pnl: 400 }), trade({})],
        summary: { open: 1, closed: 1, wins: 1, pnl: 400, winRate: 100 } }));
      expect(stockPrices).toHaveBeenCalledOnceWith(['INFY']);
      const c = cells();
      expect(c[3]).toBe('₹1,020 +1.50% today');
      expect(c[4]).toBe('₹950 6.9% away');
      expect(c[5]).toBe('₹1,100 7.8% away');
      expect(c[6]).toBe('+₹80 +2.00% so far');
      expect(cells(1)[1]).toBe('4');   // 0 are still held, but 4 were traded
      expect(cells(1)[3]).toBe('₹1,100 sold');
      expect(cells(1)[6]).toBe('+₹400');
      expect(tile()).toBe('Open1+₹80 now');
    });

    it('says when a level is reached, and shows no total while a price is missing', () => {
      stockPrices.and.returnValue(of({ INFY: price(940, null) }));
      create(baseView({ trades: [trade({}), trade({ id: 'b', symbol: 'TCS' })], summary: { open: 2, closed: 0, wins: 0, pnl: 0, winRate: null } }));
      expect(cells()[3]).toBe('₹940');
      expect(cells()[4]).toBe('₹950 reached');
      expect(cells()[6]).toBe('−₹240 −6.00% so far');
      expect(cells(1)[3]).toBe('—');
      expect(tile()).toBe('Open2');
    });

    it('counts the part of a position that is already sold', () => {
      stockPrices.and.returnValue(of({ INFY: price(1020) }));
      create(baseView({ trades: [trade({ quantity: 3, soldQuantity: 1, soldValue: 1010 })] }));
      expect(comp.livePnl(comp.view()!.trades[0])).toBe(70);
    });

    it('updates every 15 seconds while NSE is open and keeps the last price when a request fails', () => {
      jasmine.clock().install();
      try {
        stockPrices.and.returnValue(of({ INFY: price(1020) }));
        create(baseView({ trades: [trade({})] }));
        stockPrices.and.returnValue(of({ INFY: price(1030) }));
        jasmine.clock().tick(15_000); fixture.detectChanges();
        expect(cells()[3]).toContain('₹1,030');
        stockPrices.and.returnValue(of({}));
        jasmine.clock().tick(15_000); fixture.detectChanges();
        expect(cells()[3]).toContain('₹1,030');
        expect(stockPrices).toHaveBeenCalledTimes(3);
      } finally { fixture.destroy(); jasmine.clock().uninstall(); }
    });

    it('loads the last price once while NSE is closed and says so', () => {
      nseOpen = false;
      jasmine.clock().install();
      try {
        stockPrices.and.returnValue(of({ INFY: price(1020) }));
        create(baseView({ trades: [trade({})] }));
        jasmine.clock().tick(45_000);
        expect(stockPrices).toHaveBeenCalledTimes(1);
        const text = (fixture.nativeElement as HTMLElement).textContent!;
        expect(text).toContain('Last / exit price');
        expect(text).toContain('NSE is closed. Showing the last prices, from 22 Dec');
      } finally { fixture.destroy(); jasmine.clock().uninstall(); }
    });
  });
});
