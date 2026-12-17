import { HttpInterceptorFn, HttpErrorResponse, HttpBackend, HttpRequest, HttpResponse } from '@angular/common/http';
import { inject } from '@angular/core';
import { Router } from '@angular/router';
import { Observable, catchError, filter, finalize, map, of, shareReplay, switchMap, take, throwError } from 'rxjs';
import { environment } from '../../environments/environment';

/**
 * Centralizes auth handling for every request to this app's own API: attaches
 * `withCredentials` so the browser sends the HttpOnly session cookies (needed even on
 * same-origin production, and essential for a cross-origin local dev server on its own
 * port), and navigates to the login page on a 401.
 *
 * The access-token cookie lasts 30 minutes and the refresh-token cookie 7 days. AuthService
 * refreshes on a timer, but a timer does not run while a tab is closed, a laptop sleeps or a
 * background tab is throttled. So a 401 from this app's own API (the backend's answer to a
 * request with no valid session) is answered by one refresh, shared by every request that hit
 * it at the same time, and the request is then sent again. Only when the refresh fails is the
 * user sent to the sign-in page, and only from a signed-in area (/app, /admin): a visitor on a
 * public page is left where they are.
 *
 * The backend's CSRF cookie mechanism (SecurityConfig.csrfCookieFilter) (re-)writes the
 * XSRF-TOKEN cookie on every request that reaches it, for Angular's withXsrfConfiguration
 * interceptor to read. The very first state-changing request in a session can land before
 * that cookie exists yet, producing a bare, bodiless 403; the identical request then
 * succeeds immediately on retry. `isCsrfCookieTimingFailure` distinguishes this case from
 * a genuine business-logic 403: this backend always returns a JSON body via
 * `ApiResponse.error(...)` for its own controller-level 403s, while a filter-level CSRF
 * rejection short-circuits before any controller runs and so never attaches a body. Only
 * the bodiless case is retried, exactly once — a genuine, persistent 403 (on any HTTP
 * method, including non-idempotent ones) fails identically on retry and is surfaced to the
 * caller unchanged, never silently replayed.
 */
function isCsrfCookieTimingFailure(err: HttpErrorResponse): boolean {
  return err.error === null || err.error === undefined || err.error === '';
}

/** Auth endpoints answer for themselves; refreshing on their 401 would loop. */
function isAuthEndpoint(url: string): boolean {
  return url.startsWith(`${environment.apiUrl}/auth/`);
}

let refreshInFlight: Observable<boolean> | null = null;

/** One refresh call at a time, sent past the interceptors (HttpBackend) so it cannot recurse. */
function refreshSession(backend: HttpBackend): Observable<boolean> {
  if (!refreshInFlight) {
    const req = new HttpRequest('POST', `${environment.apiUrl}/auth/refresh`, {}, { withCredentials: true });
    refreshInFlight = backend.handle(req).pipe(
      filter((e): e is HttpResponse<any> => e instanceof HttpResponse),
      take(1),
      map(res => res.body?.success === true),
      catchError(() => of(false)),
      finalize(() => { refreshInFlight = null; }),
      shareReplay(1)
    );
  }
  return refreshInFlight;
}

function sendToSignIn(router: Router): void {
  const url = router.url || '';
  if (url.startsWith('/app') || (url.startsWith('/admin') && !url.startsWith('/admin-login'))) {
    router.navigate(['/']);
  }
}

export const authInterceptor: HttpInterceptorFn = (req, next) => {
  const router = inject(Router);
  const backend = inject(HttpBackend);
  const isOwnApi = req.url.startsWith(environment.apiUrl);

  let authedReq = req;
  if (isOwnApi) {
    authedReq = authedReq.clone({ withCredentials: true });
  }

  return next(authedReq).pipe(
    catchError(err => {
      if (isOwnApi && err instanceof HttpErrorResponse && err.status === 403 && isCsrfCookieTimingFailure(err)) {
        // Retry once: a genuine, persistent 403 fails identically on retry and is still
        // surfaced normally; only a one-off, first-request CSRF-cookie-timing 403 is
        // absorbed here. A bodied (genuine business-logic) 403 never reaches this branch
        // at all, regardless of HTTP method.
        return next(authedReq).pipe(
          catchError(retryErr => {
            if (isOwnApi && retryErr?.status === 401 && !isAuthEndpoint(req.url)) {
              sendToSignIn(router);
            }
            return throwError(() => retryErr);
          })
        );
      }
      if (isOwnApi && err instanceof HttpErrorResponse && err.status === 401 && !isAuthEndpoint(req.url)) {
        return refreshSession(backend).pipe(
          switchMap(refreshed => {
            if (!refreshed) {
              sendToSignIn(router);
              return throwError(() => err);
            }
            return next(authedReq).pipe(
              catchError(retryErr => {
                if (retryErr?.status === 401) sendToSignIn(router);
                return throwError(() => retryErr);
              })
            );
          })
        );
      }
      return throwError(() => err);
    })
  );
};
