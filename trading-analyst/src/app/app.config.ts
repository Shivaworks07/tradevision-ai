import { ApplicationConfig, inject } from '@angular/core';
import { provideRouter, withNavigationErrorHandler } from '@angular/router';
import { provideHttpClient, withInterceptors, withXsrfConfiguration, withXhr } from '@angular/common/http';
import { routes } from './app.routes';
import { authInterceptor } from './interceptors/auth.interceptor';
import { UpdateService } from './services/update.service';

export const appConfig: ApplicationConfig = {
  providers: [
    // After a release, an app left open asks for screen files the server no longer has.
    provideRouter(routes, withNavigationErrorHandler(e => { void inject(UpdateService).onNavigationError(e); })),
    // Matches the backend's CSRF protection (SecurityConfig's CookieCsrfTokenRepository),
    // whose default cookie/header names (XSRF-TOKEN / X-XSRF-TOKEN) are designed for exactly
    // this interoperability with Angular. The auth interceptor's withCredentials already
    // makes the browser send the XSRF-TOKEN cookie automatically; this makes Angular read
    // it and echo it back as the header Spring Security expects on every state-changing
    // request.
    provideHttpClient(withXhr(), withInterceptors([authInterceptor]), withXsrfConfiguration({
      cookieName: 'XSRF-TOKEN',
      headerName: 'X-XSRF-TOKEN'
    }))
  ]
};
