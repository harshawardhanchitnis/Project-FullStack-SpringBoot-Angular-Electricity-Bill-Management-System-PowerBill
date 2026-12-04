import { HttpClient } from '@angular/common/http';
import { Component, inject, signal } from '@angular/core';
import { NonNullableFormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { LucideEye, LucideEyeOff } from '@lucide/angular';
import { firstValueFrom } from 'rxjs';
import { problemMessage } from '../../core/ui-state';

/** Email links carry their one-time token in the URL fragment, which never reaches servers or logs. */
function fragmentToken(): string | null {
  const match = /token=([A-Za-z0-9_-]{43})/.exec(window.location.hash);
  if (match) history.replaceState(null, '', window.location.pathname);
  return match?.[1] ?? null;
}

@Component({
  imports: [ReactiveFormsModule, RouterLink],
  template: `
    <h1 class="h-page">Reset your password</h1>
    @if (sent()) {
      <p role="status" class="mt-4 rounded-lg bg-ok-soft px-3 py-3 text-sm">
        If an account exists for that email, a reset link is on its way. The link expires in 20 minutes.
      </p>
    } @else {
      <p class="mt-1 text-sm text-muted">Enter your account email and we will send a reset link.</p>
      @if (error()) { <p role="alert" class="mt-4 rounded-lg bg-bad-soft px-3 py-2 text-sm">{{ error() }}</p> }
      <form class="mt-6 space-y-4" [formGroup]="form" (ngSubmit)="submit()" novalidate>
        <div>
          <label class="label" for="forgot-email">Email</label>
          <input id="forgot-email" class="input" type="email" formControlName="email" autocomplete="email" />
        </div>
        <button type="submit" class="btn-primary w-full" [disabled]="busy() || form.invalid">Send reset link</button>
      </form>
    }
    <p class="mt-6 text-center text-sm"><a routerLink="/auth/login" class="font-medium text-brand hover:underline">Back to sign in</a></p>
  `,
})
export class ForgotPassword {
  private readonly http = inject(HttpClient);
  protected readonly sent = signal(false);
  protected readonly busy = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly form = inject(NonNullableFormBuilder).group({
    email: ['', [Validators.required, Validators.email]],
  });

  protected async submit(): Promise<void> {
    this.busy.set(true);
    try {
      await firstValueFrom(this.http.post('/api/v1/auth/forgot-password', this.form.getRawValue()));
      this.sent.set(true);
    } catch (error) {
      this.error.set(problemMessage(error));
    } finally {
      this.busy.set(false);
    }
  }
}

@Component({
  imports: [ReactiveFormsModule, RouterLink, LucideEye, LucideEyeOff],
  template: `
    <h1 class="h-page">Choose a new password</h1>
    @if (done()) {
      <p role="status" class="mt-4 rounded-lg bg-ok-soft px-3 py-3 text-sm">Your password was changed and other sessions were signed out.</p>
      <a routerLink="/auth/login" class="btn-primary mt-6 w-full">Sign in</a>
    } @else if (!token) {
      <p role="alert" class="mt-4 rounded-lg bg-bad-soft px-3 py-3 text-sm">This reset link is incomplete. Request a new one.</p>
      <a routerLink="/auth/forgot-password" class="btn-secondary mt-6 w-full">Request a new link</a>
    } @else {
      @if (error()) { <p role="alert" class="mt-4 rounded-lg bg-bad-soft px-3 py-2 text-sm">{{ error() }}</p> }
      <form class="mt-6 space-y-4" [formGroup]="form" (ngSubmit)="submit()" novalidate>
        <div>
          <label class="label" for="new-password">New password</label>
          <div class="relative">
            <input id="new-password" class="input pr-11" [type]="revealNew() ? 'text' : 'password'" formControlName="password"
                   autocomplete="new-password" aria-describedby="new-password-hint" />
            <button type="button" class="absolute inset-y-0 right-0 flex w-10 items-center justify-center text-faint hover:text-ink"
                    [attr.aria-label]="revealNew() ? 'Hide new password' : 'Show new password'" (click)="revealNew.set(!revealNew())">
              @if (revealNew()) { <svg lucideEyeOff [size]="17" aria-hidden="true"></svg> }
              @else { <svg lucideEye [size]="17" aria-hidden="true"></svg> }
            </button>
          </div>
          <p id="new-password-hint" class="hint">At least 12 characters.</p>
        </div>
        <div>
          <label class="label" for="confirm-password">Confirm password</label>
          <div class="relative">
            <input id="confirm-password" class="input pr-11" [type]="revealConfirm() ? 'text' : 'password'" formControlName="confirm"
                   autocomplete="new-password" [attr.aria-invalid]="mismatch()" />
            <button type="button" class="absolute inset-y-0 right-0 flex w-10 items-center justify-center text-faint hover:text-ink"
                    [attr.aria-label]="revealConfirm() ? 'Hide confirmed password' : 'Show confirmed password'"
                    (click)="revealConfirm.set(!revealConfirm())">
              @if (revealConfirm()) { <svg lucideEyeOff [size]="17" aria-hidden="true"></svg> }
              @else { <svg lucideEye [size]="17" aria-hidden="true"></svg> }
            </button>
          </div>
          @if (mismatch()) { <p class="field-error">The passwords do not match.</p> }
        </div>
        <button type="submit" class="btn-primary w-full" [disabled]="busy()">Change password</button>
      </form>
    }
  `,
})
export class ResetPassword {
  private readonly http = inject(HttpClient);
  protected readonly token = fragmentToken();
  protected readonly done = signal(false);
  protected readonly busy = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly mismatch = signal(false);
  protected readonly revealNew = signal(false);
  protected readonly revealConfirm = signal(false);
  protected readonly form = inject(NonNullableFormBuilder).group({
    password: ['', [Validators.required, Validators.minLength(12), Validators.maxLength(128)]],
    confirm: ['', Validators.required],
  });

  protected async submit(): Promise<void> {
    const { password, confirm } = this.form.getRawValue();
    this.mismatch.set(password !== confirm);
    if (this.form.invalid || password !== confirm) {
      this.error.set(this.form.invalid ? 'Use at least 12 characters.' : null);
      return;
    }
    this.busy.set(true);
    try {
      await firstValueFrom(this.http.post('/api/v1/auth/reset-password', { token: this.token, password }));
      this.done.set(true);
    } catch (error) {
      this.error.set(problemMessage(error, 'This link is invalid or expired.'));
    } finally {
      this.busy.set(false);
    }
  }
}

@Component({
  imports: [ReactiveFormsModule, RouterLink, LucideEye, LucideEyeOff],
  template: `
    <h1 class="h-page">Verify your email</h1>
    @if (done()) {
      <p role="status" class="mt-4 rounded-lg bg-ok-soft px-3 py-3 text-sm">Your email address is verified. You can sign in now.</p>
      <a routerLink="/auth/login" class="btn-primary mt-6 w-full">Continue to sign in</a>
    } @else if (!token) {
      <p role="alert" class="mt-4 rounded-lg bg-bad-soft px-3 py-3 text-sm">This link is invalid or expired.</p>
      <p class="mt-3 text-sm text-muted">Sign in with your password and we will email you a new link.</p>
      <a routerLink="/auth/login" class="btn-primary mt-6 w-full">Go to sign in</a>
    } @else {
      <p class="mt-1 text-sm text-muted">Enter the password chosen when the account was created to confirm this email address.</p>
      @if (error()) { <p role="alert" class="mt-4 rounded-lg bg-bad-soft px-3 py-2 text-sm">{{ error() }}</p> }
      <form class="mt-6 space-y-4" [formGroup]="form" (ngSubmit)="submit()" novalidate>
        <div>
          <label class="label" for="verify-password">Password</label>
          <div class="relative">
            <input id="verify-password" class="input pr-11" [type]="reveal() ? 'text' : 'password'" formControlName="password"
                   autocomplete="current-password" />
            <button type="button" class="absolute inset-y-0 right-0 flex w-10 items-center justify-center text-faint hover:text-ink"
                    [attr.aria-label]="reveal() ? 'Hide password' : 'Show password'" (click)="reveal.set(!reveal())">
              @if (reveal()) { <svg lucideEyeOff [size]="17" aria-hidden="true"></svg> }
              @else { <svg lucideEye [size]="17" aria-hidden="true"></svg> }
            </button>
          </div>
        </div>
        <button type="submit" class="btn-primary w-full" [disabled]="busy()">Verify email</button>
      </form>
      <p class="mt-6 text-sm text-muted">
        Did not create this account? Ignore the email: nobody can use the account until it is verified. To use this address
        yourself, <a routerLink="/auth/forgot-password" class="font-medium text-brand hover:underline">reset the password</a>.
      </p>
    }
  `,
})
export class VerifyEmail {
  private readonly http = inject(HttpClient);
  protected readonly token = fragmentToken();
  protected readonly done = signal(false);
  protected readonly busy = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly reveal = signal(false);
  protected readonly form = inject(NonNullableFormBuilder).group({
    password: ['', [Validators.required, Validators.maxLength(128)]],
  });

  protected async submit(): Promise<void> {
    if (this.form.invalid) {
      this.error.set('Enter your password.');
      return;
    }
    this.busy.set(true);
    this.error.set(null);
    try {
      const { password } = this.form.getRawValue();
      await firstValueFrom(this.http.post('/api/v1/auth/verify-email', { token: this.token, password }));
      this.done.set(true);
    } catch (error) {
      this.error.set(problemMessage(error, 'This link is invalid or expired.'));
    } finally {
      this.busy.set(false);
    }
  }
}
