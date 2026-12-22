import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter } from '@angular/router';
import { CallHistoryComponent } from './call-history.component';
import { CurrencyService } from '../../services/currency.service';

describe('CallHistoryComponent prices', () => {
  let fixture: ComponentFixture<CallHistoryComponent>;
  let currency: CurrencyService;
  const levels = () => Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('.cl-item')).map(e => e.textContent!.trim()).join(' ');
  const show = (market: string, call: object) => {
    const c = fixture.componentInstance;
    c.symbol = 'X'; c.market = market; c.expanded = true;
    c.calls = [{ id: '1', direction: 'LONG', result: 'PENDING', confidence: 60, calledAt: '2026-12-22T19:16:00Z', ...call } as any];
    fixture.detectChanges();
  };

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [CallHistoryComponent],
      providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])],
    }).compileComponents();
    fixture = TestBed.createComponent(CallHistoryComponent);
    spyOnProperty(fixture.componentInstance.auth, 'isLoggedIn', 'get').and.returnValue(true);
    currency = TestBed.inject(CurrencyService);
    currency.usdToInr.set(90);
  });

  const coin = { entryPrice: 0.1532, stopLoss: 0.1502, target1: 0.1577, target2: 0.1621, target3: 0.168 };

  it('shows a saved crypto call in the chosen currency, and follows a switch', () => {
    currency.currency.set('INR');
    show('CRYPTO', coin);
    expect(levels()).toBe('E: ₹13.7880 SL: ₹13.5180 T1: ₹14.1930 T2: ₹14.5890 T3: ₹15.1200');
    currency.currency.set('USD');
    fixture.detectChanges();
    expect(levels()).toBe('E: $0.153200 SL: $0.150200 T1: $0.157700 T2: $0.162100 T3: $0.168000');
  });

  it('keeps stock calls in rupees whatever is chosen', () => {
    currency.currency.set('USD');
    show('STOCK', { entryPrice: 1262.4, stopLoss: 1240, target1: 1296, target2: 1330, target3: 1374 });
    expect(levels()).toContain('E: ₹1,262.40 SL: ₹1,240.00');
  });

  it('tells the levels of a tiny coin apart', () => {
    currency.currency.set('USD');
    show('CRYPTO', { ...coin, entryPrice: 0.00001234, stopLoss: 0.00001212 });
    expect(levels()).toContain('E: $0.00001234 SL: $0.00001212');
  });
});
