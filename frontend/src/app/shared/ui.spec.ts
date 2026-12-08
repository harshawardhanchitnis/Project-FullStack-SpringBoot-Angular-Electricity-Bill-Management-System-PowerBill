import { Component, signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { CursorPager, Pager, StatusBadge } from './ui';

@Component({
  imports: [StatusBadge, Pager],
  template: `
    <app-badge [status]="status()" />
    <app-pager [page]="page()" [size]="10" [total]="35" (pageChange)="page.set($event)" />
  `,
})
class Host {
  readonly status = signal('OVERDUE');
  readonly page = signal(0);
}

@Component({
  imports: [CursorPager],
  template: `<app-cursor-pager [page]="page()" [size]="10" [count]="count()" [hasNext]="hasNext()" (pageChange)="page.set($event)" />`,
})
class CursorHost {
  readonly page = signal(0);
  readonly count = signal(10);
  readonly hasNext = signal(true);
}

describe('shared UI', () => {
  it('pages through keyset results without a total', async () => {
    const fixture = TestBed.createComponent(CursorHost);
    await fixture.whenStable();
    const view: HTMLElement = fixture.nativeElement;
    expect(view.querySelector('nav')?.textContent).toContain('1–10');
    expect(view.querySelector('nav')?.textContent).not.toContain('of');
    const [previous, next] = Array.from(view.querySelectorAll('button'));
    expect(previous.disabled).toBe(true);
    next.click();
    await fixture.whenStable();
    expect(fixture.componentInstance.page()).toBe(1);

    fixture.componentInstance.count.set(4);
    fixture.componentInstance.hasNext.set(false);
    await fixture.whenStable();
    expect(view.querySelector('nav')?.textContent).toContain('11–14');
    expect((view.querySelectorAll('button')[1] as HTMLButtonElement).disabled).toBe(true);

    fixture.componentInstance.page.set(0);
    await fixture.whenStable();
    expect(view.querySelector('nav')).toBeNull();
  });

  it('renders a status badge with its tone and pages through results', async () => {
    const fixture = TestBed.createComponent(Host);
    await fixture.whenStable();
    const view: HTMLElement = fixture.nativeElement;
    const badge = view.querySelector('.badge')!;
    expect(badge.textContent?.trim()).toBe('Overdue');
    expect(badge.className).toContain('text-bad');

    expect(view.querySelector('nav')?.textContent).toContain('1–10 of 35');
    const [previous, next] = Array.from(view.querySelectorAll('button'));
    expect(previous.disabled).toBe(true);
    next.click();
    await fixture.whenStable();
    expect(fixture.componentInstance.page()).toBe(1);
    expect(view.querySelector('nav')?.textContent).toContain('11–20 of 35');

    fixture.componentInstance.status.set('PAID');
    await fixture.whenStable();
    expect(view.querySelector('.badge')?.className).toContain('text-ok');
  });
});
