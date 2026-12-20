import { TestBed } from '@angular/core/testing';
import { signal } from '@angular/core';
import { CryptoScannerComponent } from './crypto-scanner.component';
import { CryptoScannerService } from '../../services/crypto-scanner.service';
import { CurrencyService } from '../../services/currency.service';

describe('CryptoScannerComponent coin count', () => {
  const universeSize = signal(0);
  let component: CryptoScannerComponent;

  beforeEach(() => {
    universeSize.set(0);
    TestBed.configureTestingModule({
      providers: [
        { provide: CryptoScannerService, useValue: { universeSize, mode: signal('SWING'), hits: signal([]), total: signal(0), done: signal(0) } },
        { provide: CurrencyService, useValue: {} },
      ],
    });
    component = TestBed.runInInjectionContext(() => new CryptoScannerComponent());
  });

  it('says "all" before the coin list is loaded, not the 250 cap', () => {
    expect(component.coinCount()).toBe('all');
  });

  it('shows how many coins passed the $1M-a-day floor once loaded', () => {
    universeSize.set(152);
    expect(component.coinCount()).toBe('152');
  });

  it('states the daily traded value a coin needs, in millions of USDT', () => {
    expect(component.minVolumeM).toBe(1);
    expect(component.maxCoins).toBe(250);
  });
});
