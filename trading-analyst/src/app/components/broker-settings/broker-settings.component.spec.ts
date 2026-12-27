import { ComponentFixture, TestBed } from '@angular/core/testing';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { RouterTestingModule } from '@angular/router/testing';
import { environment } from '../../../environments/environment';
import { BrokerSettingsComponent } from './broker-settings.component';
import { provideHttpClient, withInterceptorsFromDi, withXhr } from '@angular/common/http';

/**
 * Covers saveRiskProfile()'s round-trip of maxSymbolExposureQuote/correlationGroups/
 * correlationGroupCaps: RiskProfileService.doUpsert on the backend unconditionally $sets
 * these fields from whatever the request DTO contains, so a save must always echo back
 * their most recently loaded values, not the backend's bare disabled/empty defaults and
 * not this component's initial (pre-load) field values — even when the save is only
 * meant to change an unrelated field like autoTradeEnabled.
 */
describe('BrokerSettingsComponent', () => {
  let component: BrokerSettingsComponent;
  let fixture: ComponentFixture<BrokerSettingsComponent>;
  let http: HttpTestingController;

  const credential = {
    id: 'cred1', broker: 'BINANCE' as const, mode: 'TESTNET' as const,
    keyHint: 'abcd', connectedAt: '', lastValidatedAt: ''
  };

  beforeEach(async () => {
    await TestBed.configureTestingModule({
    imports: [BrokerSettingsComponent, RouterTestingModule],
    providers: [provideHttpClient(withXhr(), withInterceptorsFromDi()), provideHttpClientTesting()]
}).compileComponents();
    fixture = TestBed.createComponent(BrokerSettingsComponent);
    component = fixture.componentInstance;
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it("shows the bot's recent decisions for the selected connection, marked BLOCK, SKIP or BOUGHT", () => {
    component.select(credential);
    http.expectOne(`${environment.apiUrl}/broker/cred1/balance`).flush({ success: true, data: [] });
    http.expectOne(`${environment.apiUrl}/broker/risk-profile/cred1`).flush({ success: false }, { status: 404, statusText: 'Not Found' });
    http.match(r => r.url.startsWith(`${environment.apiUrl}/broker/orders/history`)).forEach(r => r.flush({ success: true, data: { items: [], total: 0 } }));
    http.expectOne(`${environment.apiUrl}/broker/cred1/decisions?limit=15`).flush({ success: true, data: [
      { at: '2026-12-21T04:35:00', symbol: 'ETHUSDT', level: 'BLOCK', code: 'REJECTED_RISK_ENGINE', text: 'Risk check: Daily loss limit reached.' },
      { at: '2026-12-21T04:30:00', symbol: 'BTCUSDT', level: 'SKIP', code: 'REJECTED_MIN_CONFIDENCE', text: 'Confidence 52% is under your minimum 60%.' },
    ] });
    http.expectOne(`${environment.apiUrl}/broker/cred1/scan-activity`).flush({ success: true, data: {
      lastRunAt: new Date().toISOString(), timeframe: '1h', minConfidence: 70, watching: ['BTCUSDT', 'ETHUSDT'],
      coins: [{ symbol: 'ETHUSDT', timeframe: '1h', direction: 'LONG', confidence: 64, checkedAt: null, candleAt: '2026-12-21T04:30:00Z', note: null }]
    } });
    expect(component.decisions()!.map(d => d.level)).toEqual(['BLOCK', 'SKIP']);
    // The server's UTC time, shown in India time.
    expect(component.decisionTime('2026-12-21T04:35:00')).toContain('10:05');
    expect(component.scan()!.watching.length).toBe(2);
    expect(component.ago(component.scan()!.lastRunAt)).toBe('just now');
    expect(component.clock('2026-12-21T04:30:00Z')).toBe('10:00');
  });

  it('says when the bot is paused after losses, and Resume starts it again', () => {
    const row = () => (fixture.nativeElement.querySelector('.bs-halt-row') as HTMLElement).textContent!;
    const paused = { autoTradeEnabled: true, tradingHalted: false, autoTradeHalted: true, autoTradeHaltReason: '3 bot trades in a row lost money.' };
    component.selected.set(credential as any);
    component.riskProfile.set(paused as any);
    fixture.detectChanges();
    http.match(() => true);
    expect(row()).toContain('Paused: 3 bot trades in a row lost money.');
    expect(row()).not.toContain('active');

    (fixture.nativeElement.querySelector('.bs-halt-row .btn-primary') as HTMLButtonElement).click();
    http.expectOne(`${environment.apiUrl}/broker/risk-profile/cred1/resume`).flush({ success: true, data: { ...paused, autoTradeHalted: false, autoTradeHaltReason: null } });
    fixture.detectChanges();
    expect(row()).toContain('Auto-trading active');

    component.riskProfile.set({ ...paused, autoTradeHalted: false, autoTradeEnabled: false } as any);
    fixture.detectChanges();
    expect(row()).toContain('Auto-trading is off');
  });

  it('scan activity: says how close each coin is, in plain words', () => {
    const call = (direction: string | null, confidence: number | null, note: string | null = null) =>
      ({ symbol: 'BTCUSDT', timeframe: '1h', direction, confidence, checkedAt: null, candleAt: null, note });
    expect(component.callText(call('LONG', 64.4), 70)).toBe('Buy call at 64%, under your 70% minimum.');
    expect(component.callLevel(call('LONG', 64.4), 70)).toBe('weak');
    expect(component.callText(call('LONG', 75), 70)).toContain('strong enough');
    expect(component.callLevel(call('LONG', 75), 70)).toBe('ready');
    expect(component.callText(call('SHORT', 80), 70)).toBe('Sell call at 80%: the bot only buys, so it waits.');
    expect(component.callText(call('WAIT', 40), 70)).toBe('No clear direction: the bot waits.');
    expect(component.callText(call(null, null, 'Not enough price history.'), 70)).toBe('Not enough price history.');
    expect(component.callLevel(call(null, null, 'x'), 70)).toBe('note');
    // "Already checked before the restart" carries the candle time and is not shown as a problem.
    expect(component.callLevel({ ...call(null, null, 'Already checked'), candleAt: '2026-12-20T13:00:00Z' }, 70)).toBe('other');
  });

  it('a connection whose key Binance refuses says so, with what to do', () => {
    fixture.detectChanges();
    http.expectOne(`${environment.apiUrl}/broker/list`).flush({ success: true, data: [
      { id: 'dead', broker: 'BINANCE', mode: 'TESTNET', keyHint: 'nU3k', connectedAt: '', lastValidatedAt: '',
        keyProblem: 'Binance refused this API key.', keyProblemSince: '2026-12-20T14:34:54Z' },
      { id: 'fine', broker: 'BINANCE', mode: 'TESTNET', keyHint: 'l7O0', connectedAt: '', lastValidatedAt: '' }] });
    http.match(() => true).forEach(r => r.flush({ success: true, data: {} }));
    fixture.detectChanges();
    const alerts = fixture.nativeElement.querySelectorAll('.bc-problem');
    expect(alerts.length).toBe(1);
    expect(alerts[0].textContent).toContain('This key has stopped working (since 20 Dec, 8:04 pm)');
    expect(alerts[0].textContent).toContain('Connect a new key above, or remove this one.');
  });

  it('recent orders: shows amount, time and plain words, and no raw status codes', () => {
    const o = (over: object) => ({ id: '1', symbol: 'ETHUSDT', side: 'SELL', type: 'OCO', requestedQuantity: 0.1342, filledQuantity: 0,
      averageFillPrice: null, status: 'ACKNOWLEDGED', orderRole: 'OCO_EXIT', triggerSource: 'MANUAL', createdAt: '2026-12-22T06:02:04.623Z', ...over }) as any;
    const waiting = o({}), entry = o({ side: 'BUY', type: 'MARKET', orderRole: 'ENTRY', status: 'FILLED', triggerSource: 'SIGNAL', filledQuantity: 0.13, averageFillPrice: 1458.45 });
    expect([component.orderStatusText(waiting), component.orderSourceText(waiting)]).toEqual(['Waiting for target or stop', 'Target and stop']);
    expect([component.orderStatusText(entry), component.orderSourceText(entry)]).toEqual(['Filled', 'Bot signal']);
    expect(component.orderSourceText(o({ orderRole: 'ENTRY' }))).toBe('Placed by you');
    expect(component.orderFailed(o({ status: 'REJECTED' }))).toBeTrue();
  });

  it('should create', () => {
    fixture.detectChanges();
    http.expectOne(`${environment.apiUrl}/broker/list`).flush({ success: true, data: [] });
    http.expectOne(`${environment.apiUrl}/user/profile`).flush({ success: true, data: {} });
    expect(component).toBeTruthy();
  });

  it('saveRiskProfile: a save that never touches maxSymbolExposureQuote/correlationGroups/correlationGroupCaps still sends back the exact values most recently loaded for them, not the backend\'s own bare defaults', () => {
    // Load a profile with these three fields genuinely configured to non-default values.
    component.select(credential);
    const getReq = http.expectOne(`${environment.apiUrl}/broker/risk-profile/cred1`);
    getReq.flush({
      success: true, data: {
        id: 'rp1', credentialId: 'cred1', autoTradeEnabled: false,
        enabledSymbols: ['BTCUSDT'], minConfidence: 75,
        maxPositionQuoteAmount: 50, maxConcurrentTrades: 1,
        dailyLossLimitQuote: 25, dailyRealizedLossQuote: 0, riskPerTradePercent: 1,
        maxTotalExposureQuote: 100, maxPriceDeviationPercent: 1.5,
        consecutiveOrderFailures: 0, circuitBreakerThreshold: 3,
        maxDrawdownPercent: 10, maxOrdersPerHour: 20, maxConsecutiveAutoTradeLosses: 3,
        maxSymbolExposureQuote: 40, // deliberately configured, non-default
        correlationGroups: { 'majors': ['BTCUSDT', 'ETHUSDT'] }, // deliberately configured
        correlationGroupCaps: { 'majors': 60 }, // deliberately configured
        btcTrendFilter: true, // a market filter turned on
        skipLosingSetups: true,
        tradingHalted: false, haltReason: '', liveAutoTradeAuthorized: false
      }
    });
    http.match(() => true).forEach(r => r.flush({ success: true, data: [] })); // balance/history/etc., irrelevant here

    // Now save WITHOUT touching maxSymbolExposureQuote/correlationGroups/correlationGroupCaps at
    // all -- e.g. a user who only came here to flip autoTradeEnabled.
    component.autoTradeEnabled = true;
    component.saveRiskProfile();

    const saveReq = http.expectOne(`${environment.apiUrl}/broker/risk-profile`);
    expect(saveReq.request.body.maxSymbolExposureQuote).toBe(40);
    expect(saveReq.request.body.correlationGroups).toEqual({ 'majors': ['BTCUSDT', 'ETHUSDT'] });
    expect(saveReq.request.body.correlationGroupCaps).toEqual({ 'majors': 60 });
    expect(saveReq.request.body.btcTrendFilter).toBeTrue();
    expect(saveReq.request.body.eventDayPause).toBeFalse();
    expect(saveReq.request.body.skipLosingSetups).toBeTrue();
    saveReq.flush({ success: true, data: {} });
  });

  // Covers that the connect form's connectMode field genuinely reaches the outgoing
  // request, for both values it can take.
  it('daily results email: shows the saved choice and saves a change', () => {
    fixture.detectChanges();
    http.expectOne(`${environment.apiUrl}/broker/list`).flush({ success: true, data: [] });
    http.expectOne(`${environment.apiUrl}/user/profile`).flush({ success: true, data: { dailySummaryEmail: true } });
    expect(component.dailySummaryEmail).toBeTrue();

    component.dailySummaryEmail = false;
    component.saveDailySummary(false);
    const req = http.expectOne(`${environment.apiUrl}/user/daily-summary`);
    expect(req.request.method).toBe('PUT');
    expect(req.request.body).toEqual({ enabled: false });
    req.flush({ success: false, message: 'User not found.' });
    expect(component.dailySummaryEmail).toBeTrue(); // a refused change is undone on screen
  });

  it('weekly report: shows the saved choice and saves a change', () => {
    fixture.detectChanges();
    http.expectOne(`${environment.apiUrl}/broker/list`).flush({ success: true, data: [] });
    http.expectOne(`${environment.apiUrl}/user/profile`).flush({ success: true, data: { weeklyReportEmail: true } });
    expect(component.weeklyReportEmail).toBeTrue();
    component.weeklyReportEmail = false;
    component.saveWeeklyReport(false);
    const req = http.expectOne(`${environment.apiUrl}/user/weekly-report`);
    expect(req.request.body).toEqual({ enabled: false });
    req.flush(null, { status: 500, statusText: 'Server Error' });
    expect(component.weeklyReportEmail).toBeTrue(); // a refused change is undone on screen
  });

  it('connect: defaults to TESTNET when the mode selector is left untouched', () => {
    fixture.detectChanges();
    http.expectOne(`${environment.apiUrl}/broker/list`).flush({ success: true, data: [] });
    http.expectOne(`${environment.apiUrl}/user/profile`).flush({ success: true, data: {} });

    component.connectApiKey = 'key1';
    component.connectApiSecret = 'secret1';
    component.connect();

    const req = http.expectOne(`${environment.apiUrl}/broker/connect`);
    expect(req.request.body.mode).toBe('TESTNET');
    req.flush({ success: true, message: 'Connected.', data: credential });
    http.match(() => true).forEach(r => r.flush({ success: true, data: [] }));
  });

  it('connect: sends mode PAPER when the user selects Paper', () => {
    fixture.detectChanges();
    http.expectOne(`${environment.apiUrl}/broker/list`).flush({ success: true, data: [] });
    http.expectOne(`${environment.apiUrl}/user/profile`).flush({ success: true, data: {} });

    component.connectMode = 'PAPER';
    component.connectApiKey = 'key1';
    component.connectApiSecret = 'secret1';
    component.connect();

    const req = http.expectOne(`${environment.apiUrl}/broker/connect`);
    expect(req.request.body.mode).toBe('PAPER');
    req.flush({ success: true, message: 'Connected.', data: { ...credential, mode: 'PAPER' } });
    http.match(() => true).forEach(r => r.flush({ success: true, data: [] }));
  });

  it('confirmLive: asks for a verification code and sends it with the token', () => {
    spyOn(window, 'confirm').and.returnValue(true);
    spyOn(window, 'prompt').and.returnValue('123456');
    component.liveConfirmToken = 'tok';

    component.confirmLive();
    http.expectOne(`${environment.apiUrl}/broker/connect/live/request-otp`).flush({ success: true, message: 'sent' });

    const req = http.expectOne(`${environment.apiUrl}/broker/connect/live/confirm`);
    expect(req.request.body).toEqual({ confirmToken: 'tok', stepUpOtp: '123456' });
    req.flush({ success: true, message: 'ok' });
    http.match(() => true).forEach(r => r.flush({ success: true, data: [] }));
  });

  it('authorizeLiveAutoTrade: sends the verification code', () => {
    spyOn(window, 'confirm').and.returnValue(true);
    spyOn(window, 'prompt').and.returnValue('654321');
    component.selected.set({ ...credential, mode: 'LIVE' });

    component.authorizeLiveAutoTrade();
    http.expectOne(`${environment.apiUrl}/broker/risk-profile/cred1/authorize-live-autotrade/request-otp`).flush({ success: true });

    const req = http.expectOne(`${environment.apiUrl}/broker/risk-profile/cred1/authorize-live-autotrade`);
    expect(req.request.body.stepUpOtp).toBe('654321');
    req.flush({ success: true, message: 'ok', data: {} });
  });

  it('changeKey: a LIVE key is changed in two steps with a verification code', () => {
    spyOn(window, 'prompt').and.returnValue('111111');
    component.selected.set({ ...credential, mode: 'LIVE' });
    component.rotateApiKeyValue = 'k2';
    component.rotateApiSecret = 's2';

    component.changeKey();
    http.expectOne(`${environment.apiUrl}/broker/cred1/rotate-key/request`).flush({ success: true, data: { confirmToken: 't2' } });
    http.expectOne(`${environment.apiUrl}/broker/cred1/rotate-key/request-otp`).flush({ success: true });
    const req = http.expectOne(`${environment.apiUrl}/broker/cred1/rotate-key/confirm`);
    expect(req.request.body).toEqual({ confirmToken: 't2', stepUpOtp: '111111' });
    req.flush({ success: true, message: 'ok' });
    http.match(() => true).forEach(r => r.flush({ success: true, data: [] }));
  });

  it('revokeAll: does nothing unless confirmed, and reloads after revoking', () => {
    const confirmSpy = spyOn(window, 'confirm').and.returnValue(false);
    spyOn(window, 'alert');
    const leave = spyOn(component, 'leaveAfterRevoke');

    component.revokeAll();
    http.expectNone(`${environment.apiUrl}/broker/emergency-revoke-all`);

    confirmSpy.and.returnValue(true);
    component.revokeAll();
    http.expectOne(`${environment.apiUrl}/broker/emergency-revoke-all`).flush({ success: true, message: 'done' });
    expect(leave).toHaveBeenCalled();
  });
});
