import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter } from '@angular/router';
import { of } from 'rxjs';
import { PositionsComponent } from './positions.component';

describe('PositionsComponent', () => {
  let component: PositionsComponent;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [PositionsComponent],
      providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])]
    }).compileComponents();
    component = TestBed.createComponent(PositionsComponent).componentInstance;
  });

  it('closeAll asks first, and does nothing when declined', () => {
    component.selectedCredentialId = 'c1';
    const call = spyOn((component as any).positionService, 'closeAll').and.returnValue(of({ success: true, data: { notClosed: [] } }));
    spyOn(component, 'refresh');
    const ask = spyOn(window, 'confirm').and.returnValue(false);
    component.closeAll();
    expect(call).not.toHaveBeenCalled();
    ask.and.returnValue(true);
    component.closeAll();
    expect(call).toHaveBeenCalledWith('c1');
  });

  it('loads the results and what holding BTC did since the first trade', () => {
    const http = TestBed.inject(HttpTestingController);
    component.selectedCredentialId = 'c1';
    (component as any).loadPerformance('c1');
    http.expectOne(r => r.url.endsWith('/positions/credential/c1/performance')).flush({
      success: true, data: { mode: 'PAPER', closedTrades: 3, netReturnPct: 1.5, firstTradeAt: '2026-12-01T10:00:00' }
    });
    expect(component.performance?.closedTrades).toBe(3);
    const kline = http.expectOne(r => r.url.includes('/api/v3/klines'));
    expect(kline.request.url).toContain(`startTime=${Date.UTC(2026, 11, 1, 10)}`);
    kline.flush([[0, '50000', '0', '0', '0', '0']]);
    http.expectOne(r => r.url.includes('/api/v3/ticker/price')).flush({ price: '55000' });
    expect(component.btcSinceStartPct).toBe(10);
    http.verify();
  });

  it('says when the fees taken off practice trades are an estimate', () => {
    const fixture = TestBed.createComponent(PositionsComponent);
    const show = (feesEstimated: number) => {
      fixture.componentInstance.performance = { mode: 'TESTNET', closedTrades: 6, netPnl: 6.69, feesPaid: 2.36, feesEstimated,
        netReturnPct: null, equityCurve: [] } as any;
      fixture.changeDetectorRef.markForCheck();
      fixture.detectChanges();
      return (fixture.nativeElement.querySelector('.perf') as HTMLElement).textContent!;
    };
    expect(show(2.36)).toContain('Fees (estimated)');
    expect(fixture.nativeElement.textContent).toContain("Binance's usual 0.1% is taken off each buy and sale");
    expect(show(0)).toContain('Fees paid');
    expect(fixture.nativeElement.textContent).not.toContain('usual 0.1%');
  });

  it('ignores a late answer for a connection the user has already left', () => {
    const http = TestBed.inject(HttpTestingController);
    component.selectedCredentialId = 'c1';
    (component as any).loadPerformance('c1');
    component.selectedCredentialId = 'c2';
    http.expectOne(r => r.url.endsWith('/credential/c1/performance')).flush({ success: true, data: { closedTrades: 9 } });
    expect(component.performance).toBeNull();
  });

  it('lists Indian financial years, April to March', () => {
    expect(PositionsComponent.financialYears(new Date(2026, 2, 31))[0]).toEqual({ start: 2025, label: 'FY 2025-26' });
    expect(PositionsComponent.financialYears(new Date(2026, 3, 1))[0]).toEqual({ start: 2026, label: 'FY 2026-27' });
    expect(PositionsComponent.financialYears(new Date(2026, 3, 1)).length).toBe(4);
  });

  it('downloads the tax CSV for the chosen year and connection', () => {
    const http = TestBed.inject(HttpTestingController);
    component.selectedCredentialId = 'c1';
    component.taxYear = 2025;
    const click = spyOn(HTMLAnchorElement.prototype, 'click');
    component.downloadTaxCsv();
    const req = http.expectOne(r => r.url.endsWith('/positions/credential/c1/tax-export?fy=2025'));
    expect(req.request.responseType).toBe('blob');
    req.flush(new Blob(['a,b']), { headers: { 'Content-Disposition': 'attachment; filename="tradevision-live-FY2025-26.csv"', 'X-Inr-Rates': 'available' } });
    expect(click).toHaveBeenCalled();
    expect(component.toast).toBeNull();
  });
});
