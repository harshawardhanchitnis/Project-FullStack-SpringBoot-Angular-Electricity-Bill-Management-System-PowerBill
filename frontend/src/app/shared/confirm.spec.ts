import { TestBed } from '@angular/core/testing';
import { ConfirmService } from './confirm';

describe('ConfirmService', () => {
  let confirm: ConfirmService;

  beforeEach(() => {
    confirm = TestBed.inject(ConfirmService);
  });

  it('exposes the pending request until it is settled', async () => {
    expect(confirm.pending()).toBeNull();
    const answer = confirm.ask({ title: 'Activate?', message: 'It applies tomorrow.', confirmLabel: 'Activate', tone: 'danger' });
    expect(confirm.pending()).toMatchObject({ title: 'Activate?', message: 'It applies tomorrow.', confirmLabel: 'Activate', tone: 'danger' });

    confirm.settle(true);
    expect(confirm.pending()).toBeNull();
    expect(await answer).toBe(true);
  });

  it('resolves false when the user cancels', async () => {
    const answer = confirm.ask({ title: 'Delete?', message: 'This cannot be undone.' });
    confirm.settle(false);
    expect(await answer).toBe(false);
  });

  it('cancels an unanswered request when a second one is asked', async () => {
    const first = confirm.ask({ title: 'First', message: 'one' });
    const second = confirm.ask({ title: 'Second', message: 'two' });
    expect(await first).toBe(false);
    expect(confirm.pending()?.title).toBe('Second');

    confirm.settle(true);
    expect(await second).toBe(true);
  });

  it('ignores a settle with nothing pending', () => {
    expect(() => confirm.settle(true)).not.toThrow();
    expect(confirm.pending()).toBeNull();
  });
});
