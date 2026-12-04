import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { VerifyEmail } from './recovery';

const TOKEN = 'T'.repeat(43);

describe('VerifyEmail', () => {
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()] });
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    http.verify();
    history.replaceState(null, '', '/');
  });

  function open(hash: string): ComponentFixture<VerifyEmail> {
    history.replaceState(null, '', `/auth/verify-email${hash}`);
    const fixture = TestBed.createComponent(VerifyEmail);
    fixture.detectChanges();
    return fixture;
  }

  function submit(fixture: ComponentFixture<VerifyEmail>, password: string): void {
    const element: HTMLElement = fixture.nativeElement;
    const input = element.querySelector<HTMLInputElement>('#verify-password')!;
    input.value = password;
    input.dispatchEvent(new Event('input'));
    element.querySelector('form')!.dispatchEvent(new Event('submit'));
  }

  async function settle(fixture: ComponentFixture<VerifyEmail>): Promise<string> {
    await fixture.whenStable();
    fixture.detectChanges();
    return (fixture.nativeElement as HTMLElement).textContent ?? '';
  }

  it('confirms the address with the token and the account password', async () => {
    const fixture = open(`#token=${TOKEN}`);
    // The token leaves the address bar as soon as it is read.
    expect(window.location.hash).toBe('');

    submit(fixture, 'my-own-password-1');
    const request = http.expectOne('/api/v1/auth/verify-email');
    expect(request.request.body).toEqual({ token: TOKEN, password: 'my-own-password-1' });
    request.flush(null, { status: 204, statusText: 'No Content' });

    expect(await settle(fixture)).toContain('Your email address is verified.');
  });

  it('keeps the form and shows why when the password is not the account password', async () => {
    const fixture = open(`#token=${TOKEN}`);
    submit(fixture, 'someone-elses-pass');
    http.expectOne('/api/v1/auth/verify-email').flush(
      { detail: 'That is not the password for this account.' },
      { status: 400, statusText: 'Bad Request' },
    );

    const text = await settle(fixture);
    expect(text).toContain('That is not the password for this account.');
    expect(text).not.toContain('Your email address is verified.');
    expect((fixture.nativeElement as HTMLElement).querySelector('#verify-password')).not.toBeNull();
  });

  it('asks for the password before calling the server', async () => {
    const fixture = open(`#token=${TOKEN}`);
    submit(fixture, '');
    http.expectNone('/api/v1/auth/verify-email');
    expect(await settle(fixture)).toContain('Enter your password.');
  });

  it('explains a link without a token and offers sign-in instead', async () => {
    const fixture = open('');
    const text = await settle(fixture);
    expect(text).toContain('This link is invalid or expired.');
    expect((fixture.nativeElement as HTMLElement).querySelector('form')).toBeNull();
  });
});
