import { inject } from '@angular/core';
import { CanActivateFn, Router } from '@angular/router';
import { AuthService } from '../services/auth.service';

/** Screen routing only; the server checks the admin role on every request. */
export const adminGuard: CanActivateFn = async () => {
  const auth   = inject(AuthService);
  const router = inject(Router);
  await auth.sessionReady;
  if (auth.isAdmin) return true;
  return router.parseUrl(auth.isLoggedIn ? '/app' : '/admin-login');
};
