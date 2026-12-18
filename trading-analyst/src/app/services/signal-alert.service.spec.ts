import { TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { SignalAlertService } from './signal-alert.service';
import { AuthService } from './auth.service';
import { LiveDataService } from './live-data.service';
import { TaEngineService } from './ta-engine.service';
import { StockAnalysisService } from './stock-analysis.service';
import { MarketHoursService } from './market-hours.service';
import { NotificationService } from './notification.service';

describe('SignalAlertService', () => {
  let service: SignalAlertService;
  let signalNow = 'BUY';
  let stockSignalNow = 'BUY';
  let nseOpen = true;
  let user: any;
  const notif = jasmine.createSpyObj('NotificationService', ['notifySignalChange']);
  const liveData = jasmine.createSpyObj('LiveDataService',
    ['getCryptoKlinesOnce', 'getIndianKlines', 'getIndianKlinesOnce']);
  const daily = Array.from({ length: 30 }, (_, i) => ({ close: 2400 + i }));

  function makeService() {
    TestBed.resetTestingModule();
    TestBed.configureTestingModule({ providers: [
      { provide: AuthService, useValue: { currentUser: () => user } },
      { provide: LiveDataService, useValue: liveData },
      { provide: TaEngineService, useValue: { analyze: () => ({
          signal: signalNow, direction: signalNow.includes('BUY') ? 'LONG' : 'SHORT', confidence: 80 }) } },
      { provide: StockAnalysisService, useValue: { analyze: () => ({
          signal: stockSignalNow, direction: stockSignalNow.includes('BUY') ? 'LONG' : 'SHORT', confidence: 72 }) } },
      { provide: MarketHoursService, useValue: { nse: () => ({ open: nseOpen }) } },
      { provide: NotificationService, useValue: notif },
    ] });
    return TestBed.inject(SignalAlertService);
  }

  beforeEach(() => {
    localStorage.removeItem('tv_alert_state:u1');
    signalNow = 'BUY';
    stockSignalNow = 'BUY';
    nseOpen = true;
    user = { id: 'u1', favoriteCryptos: ['BTC'], favoriteStocks: [] };
    notif.notifySignalChange.calls.reset();
    liveData.getCryptoKlinesOnce.calls.reset();
    liveData.getIndianKlines.calls.reset();
    liveData.getIndianKlinesOnce.calls.reset();
    liveData.getCryptoKlinesOnce.and.returnValue(of([{ close: 100 }]));
    liveData.getIndianKlines.and.returnValue(of(daily));
    liveData.getIndianKlinesOnce.and.returnValue(of(daily));
    service = makeService();
  });

  afterEach(() => {
    service.stop();
    localStorage.removeItem('tv_alert_state:u1');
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
  });

  it('alerts when a starred NSE stock changes while the market is open', () => {
    user.favoriteStocks = ['RELIANCE'];
    service.check();
    expect(liveData.getIndianKlines).toHaveBeenCalledWith('RELIANCE.NS');

    stockSignalNow = 'STRONG SELL';
    service.check();

    expect(notif.notifySignalChange).toHaveBeenCalledOnceWith('RELIANCE', 'BUY', 'STRONG SELL', 72, 2429, 'STOCK');
    // Weekly candles are cached, so the second check fetched only the daily ones.
    expect(liveData.getIndianKlinesOnce).toHaveBeenCalledTimes(1);
  });

  it('does not check stocks while NSE is closed', () => {
    user.favoriteStocks = ['TCS'];
    nseOpen = false;
    service.check();
    expect(liveData.getIndianKlines).not.toHaveBeenCalled();
    expect(service.status()).toEqual(jasmine.objectContaining({ coins: 1, stocks: 1, nseOpen: false }));
  });

  it('watches the last stock analysed', () => {
    user.favoriteCryptos = [];
    service.followStock('INFY.NS');
    service.check();
    expect(liveData.getIndianKlines).toHaveBeenCalledWith('INFY.NS');
    expect(service.status().stocks).toBe(1);
  });

  it('remembers signals across a reload, so a change since then still alerts', () => {
    service.start(() => false);          // records BUY
    service.stop();

    signalNow = 'SELL';
    const reloaded = makeService();
    reloaded.start(() => false);         // first check after the reload

    expect(notif.notifySignalChange).toHaveBeenCalledOnceWith('BTC', 'BUY', 'SELL', 80, 100, 'CRYPTO');
    reloaded.stop();
  });

  it('treats a remembered signal older than 12 hours as a fresh start', () => {
    localStorage.setItem('tv_alert_state:u1', JSON.stringify({
      'BTCUSDT:1h': { signal: 'BUY', at: Date.now() - 13 * 3600_000 } }));
    signalNow = 'SELL';
    service.start(() => false);
    expect(notif.notifySignalChange).not.toHaveBeenCalled();
  });
});
