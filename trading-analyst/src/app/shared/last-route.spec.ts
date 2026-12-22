import { LAST_ROUTE_KEY, lastRoute, rememberRoute } from './last-route';

describe('last route', () => {
  afterEach(() => localStorage.removeItem(LAST_ROUTE_KEY));

  it('opens Stocks the first time, then the screen used last', () => {
    localStorage.removeItem(LAST_ROUTE_KEY);
    expect(lastRoute()).toBe('stocks');
    rememberRoute('/app/crypto?coin=BTC');
    expect(lastRoute()).toBe('crypto');
    rememberRoute('/app/alerts');
    expect(lastRoute()).toBe('alerts');
  });

  it('ignores screens that should not reopen, and anything stored by hand', () => {
    rememberRoute('/app/ipo');
    rememberRoute('/admin');
    rememberRoute('/app/forex');
    expect(lastRoute()).toBe('ipo');
    localStorage.setItem(LAST_ROUTE_KEY, '../../evil');
    expect(lastRoute()).toBe('stocks');
  });
});
