import { TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { SignalAlertService } from './signal-alert.service';
import { AuthService } from './auth.service';
import { LiveDataService } from './live-data.service';
import { TaEngineService } from './ta-engine.service';
import { NotificationService } from './notification.service';

describe('SignalAlertService', () => {
  let service: SignalAlertService;
  let signalNow = 'BUY';
  const notif = jasmine.createSpyObj('NotificationService', ['notifySignalChange']);
  const liveData = jasmine.createSpyObj('LiveDataService', ['getCryptoKlinesOnce']);

  beforeEach(() => {
    signalNow = 'BUY';
    notif.notifySignalChange.calls.reset();
    liveData.getCryptoKlinesOnce.calls.reset();
    liveData.getCryptoKlinesOnce.and.returnValue(of([{ close: 100 }]));
    TestBed.configureTestingModule({ providers: [
      { provide: AuthService, useValue: { currentUser: () => ({ favoriteCryptos: ['BTC'] }) } },
      { provide: LiveDataService, useValue: liveData },
      { provide: TaEngineService, useValue: { analyze: () => ({
          signal: signalNow, direction: signalNow.includes('BUY') ? 'LONG' : 'SHORT', confidence: 80 }) } },
      { provide: NotificationService, useValue: notif },
    ] });
    service = TestBed.inject(SignalAlertService);
  });

  it('alerts only when a watchlist signal changes', () => {
    service.check();
    service.check();
    expect(notif.notifySignalChange).not.toHaveBeenCalled();

    signalNow = 'SELL';
    service.check();

    expect(notif.notifySignalChange).toHaveBeenCalledOnceWith('BTC', 'BUY', 'SELL', 80, 100, 'CRYPTO');
  });

  it('watches the last chart viewed once the crypto page is closed', () => {
    let onCryptoPage = true;
    service.start(() => onCryptoPage);
    service.follow({ symbol: 'ETH', binance: 'ETHUSDT', interval: '15m' });
    liveData.getCryptoKlinesOnce.calls.reset();

    service.check();
    expect(liveData.getCryptoKlinesOnce).not.toHaveBeenCalledWith('ETHUSDT', '15m', 150);

    onCryptoPage = false;
    service.check();
    expect(liveData.getCryptoKlinesOnce).toHaveBeenCalledWith('ETHUSDT', '15m', 150);
    service.stop();
  });
});
