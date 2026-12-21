export const environment = {
  production:       false,
  apiUrl:           '/api',
  binanceUrl:       '/binance-spot',        // dev: use ng proxy
  binanceWsUrl:     'wss://stream.binance.com:9443', // public market-data WebSocket (no key); the browser connects directly, same host in dev and prod
  binanceFuturesUrl:'/binance-futures',
  forexUrl:         '/forex-api',
  yahooUrl:         '/yf-api',
  coingeckoUrl:     '/coingecko-api',  // proxied through the backend, same pattern as forex/yahoo, to satisfy CSP
  appName:          'TradeVision 360',
  version:          '1.0.0',
};
