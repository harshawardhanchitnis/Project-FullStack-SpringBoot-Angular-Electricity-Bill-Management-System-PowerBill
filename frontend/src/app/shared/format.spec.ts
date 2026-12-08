import {
  DayPipe, HumanizePipe, InrPipe, KwhPipe, MomentPipe, PeriodPipe, RelativePipe, day, humanize, inr, kwh, moment, period, relative,
} from './format';
import { renderMarkdown } from '../layout/copilot';
import { passwordStrength } from '../features/auth/register';
import { slaText } from '../features/customer/support';
import { Complaint } from '../core/models';

describe('formatting', () => {
  it('formats rupees with Indian digit grouping and kWh with units', () => {
    expect(inr(1234567.5)).toBe('₹12,34,567.50');
    expect(inr(null)).toBe('—');
    expect(inr(2604.18, true)).toBe('₹2,604');
    expect(kwh(412.5)).toBe('412.5 kWh');
    expect(humanize('SOLAR_OFF_PEAK')).toBe('Solar off peak');
    expect(humanize('UPI')).toBe('UPI');
    expect(humanize('NET_BANKING')).toBe('Net banking');
    expect(humanize('SLA_BREACHED')).toBe('SLA breached');
    expect(period('2026-10')).toBe('October 2026');
  });
});

describe('date and number formatting', () => {
  afterEach(() => vi.useRealTimers());

  it('shows a dash for missing values instead of formatting them', () => {
    expect(inr(undefined)).toBe('—');
    expect(kwh(null)).toBe('—');
    expect(kwh(undefined)).toBe('—');
    expect(day(null)).toBe('—');
    expect(day('')).toBe('—');
    expect(moment(undefined)).toBe('—');
    expect(humanize(null)).toBe('');
    expect(humanize('')).toBe('');
  });

  it('keeps paise, rounds the short rupee form and signs refunds', () => {
    expect(inr(0)).toBe('₹0.00');
    expect(inr(-250)).toBe('-₹250.00');
    expect(inr(99.5, true)).toBe('₹100');
    expect(kwh(0)).toBe('0 kWh');
    expect(kwh(1234.567)).toBe('1,234.57 kWh');
  });

  it('reads a date-only value as that calendar day in any time zone', () => {
    expect(day('2026-10-05')).toBe('5 Oct 2026');
    expect(day('2026-01-31')).toBe('31 Jan 2026');
  });

  it('formats timestamps as Indian Standard Time', () => {
    expect(moment('2026-10-05T12:00:00Z')).toMatch(/^5 Oct, 05:30\spm$/i);
    expect(moment('2026-10-05T20:00:00Z')).toMatch(/^6 Oct, 01:30\sam$/i);
  });

  it('formats billing periods in full or short form without shifting the month', () => {
    expect(period('2026-01')).toBe('January 2026');
    expect(period('2026-12', true)).toBe('Dec 26');
  });

  it('describes timestamps relative to now in the largest whole unit', () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date('2026-11-20T10:00:00Z'));
    expect(relative('2026-11-20T10:00:00Z')).toBe('now');
    expect(relative('2026-11-20T09:59:30Z')).toBe('30 seconds ago');
    expect(relative('2026-11-20T09:55:00Z')).toBe('5 minutes ago');
    expect(relative('2026-11-20T12:00:00Z')).toBe('in 2 hours');
    expect(relative('2026-11-19T10:00:00Z')).toBe('yesterday');
    expect(relative('2026-11-23T10:00:00Z')).toBe('in 3 days');
  });

  it('keeps known acronyms upper case anywhere in a label', () => {
    expect(humanize('KYC_PENDING')).toBe('KYC pending');
    expect(humanize('METER_ID')).toBe('Meter ID');
    expect(humanize('EV_CHARGING')).toBe('EV charging');
    expect(humanize('GST')).toBe('GST');
    expect(humanize('OVERDUE')).toBe('Overdue');
  });

  it('exposes every formatter as a pipe with the same output', () => {
    expect(new InrPipe().transform(1500, true)).toBe(inr(1500, true));
    expect(new KwhPipe().transform(12)).toBe('12 kWh');
    expect(new DayPipe().transform('2026-10-05')).toBe('5 Oct 2026');
    expect(new MomentPipe().transform(null)).toBe('—');
    expect(new PeriodPipe().transform('2026-03', true)).toBe('Mar 26');
    expect(new HumanizePipe().transform('NET_BANKING')).toBe('Net banking');
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date('2026-11-20T10:00:00Z'));
    expect(new RelativePipe().transform('2026-11-20T09:00:00Z')).toBe('1 hour ago');
  });
});

describe('Energy Explainer markdown', () => {
  it('escapes HTML before applying the markdown subset', () => {
    const html = renderMarkdown('**Total** <img src=x onerror=alert(1)>\n- one\n- two\n> quote');
    expect(html).toContain('<strong>Total</strong> &lt;img src=x onerror=alert(1)&gt;');
    expect(html).toContain('<ul><li>one</li><li>two</li></ul>');
    expect(html).toContain('<blockquote>quote</blockquote>');
    expect(html).not.toContain('<img');
  });
});

describe('password strength', () => {
  it('requires twelve characters and rewards variety', () => {
    expect(passwordStrength('Short1!').score).toBe(0);
    expect(passwordStrength('alllowercaseletters').label).toBe('Fair');
    expect(passwordStrength('Mixed-Case-Passphrase-42').score).toBe(5);
  });
});

describe('SLA labels', () => {
  const base = { status: 'OPEN', slaBreached: false } as Complaint;

  it('flags breached and nearly due tickets', () => {
    const late = slaText({ ...base, slaDueAt: new Date(Date.now() - 3600_000).toISOString() });
    expect(late.tone).toContain('text-bad');
    const soon = slaText({ ...base, slaDueAt: new Date(Date.now() + 2 * 3600_000).toISOString() });
    expect(soon.tone).toContain('text-warn');
    const resolved = slaText({ ...base, status: 'RESOLVED', slaDueAt: new Date().toISOString() });
    expect(resolved.text).toBe('Within SLA');
  });
});
