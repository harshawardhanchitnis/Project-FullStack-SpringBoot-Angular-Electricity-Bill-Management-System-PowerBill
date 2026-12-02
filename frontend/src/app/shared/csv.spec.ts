import { csvCell, exportCsv, toCsv } from './csv';

describe('CSV export', () => {
  it('quotes cells with commas, quotes and line breaks', () => {
    expect(csvCell('Pune, MH')).toBe('"Pune, MH"');
    expect(csvCell('say "hi"')).toBe('"say ""hi"""');
    expect(csvCell('line\nbreak')).toBe('"line\nbreak"');
    expect(csvCell(null)).toBe('');
    expect(csvCell(42.5)).toBe('42.5');
    expect(csvCell(true)).toBe('true');
  });

  it('neutralises spreadsheet formulas in text cells but keeps negative numbers', () => {
    expect(csvCell('=HYPERLINK("x")')).toBe('"\'=HYPERLINK(""x"")"');
    expect(csvCell('+91 98765')).toBe("'+91 98765");
    expect(csvCell('@SUM(A1)')).toBe("'@SUM(A1)");
    expect(csvCell(-120)).toBe('-120');
  });

  it('writes a header row and one CRLF-separated line per row', () => {
    const csv = toCsv([{ bill: 'GIQ-1', amount: 1200 }, { bill: 'GIQ-2', amount: 0 }], [
      { header: 'Bill', value: (row) => row.bill },
      { header: 'Amount', value: (row) => row.amount },
    ]);
    expect(csv).toBe('Bill,Amount\r\nGIQ-1,1200\r\nGIQ-2,0');
  });

  it('saves the CSV with a UTF-8 byte-order mark so Excel keeps the rupee sign', async () => {
    const originalCreate = URL.createObjectURL;
    const originalRevoke = URL.revokeObjectURL;
    const createObjectURL = vi.fn<(blob: Blob) => string>(() => 'blob:gridiq/export');
    URL.createObjectURL = createObjectURL;
    URL.revokeObjectURL = vi.fn();
    const names: string[] = [];
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      names.push(this.download);
    });
    vi.useFakeTimers({ toFake: ['setTimeout'] });
    try {
      exportCsv('bills.csv', [{ bill: 'GIQ-1', amount: '₹1,200' }], [
        { header: 'Bill', value: (row) => row.bill },
        { header: 'Amount', value: (row) => row.amount },
      ]);
      expect(names).toEqual(['bills.csv']);
      const saved = createObjectURL.mock.calls[0][0];
      expect(saved.type).toBe('text/csv;charset=utf-8');
      const bytes = new Uint8Array(await new Promise<ArrayBuffer>((resolve) => {
        const reader = new FileReader();
        reader.onload = () => resolve(reader.result as ArrayBuffer);
        reader.readAsArrayBuffer(saved);
      }));
      expect(Array.from(bytes.slice(0, 3))).toEqual([0xef, 0xbb, 0xbf]);
      expect(new TextDecoder().decode(bytes.slice(3))).toBe('Bill,Amount\r\nGIQ-1,"₹1,200"');
      vi.advanceTimersByTime(1000);
      expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:gridiq/export');
    } finally {
      vi.useRealTimers();
      vi.restoreAllMocks();
      URL.createObjectURL = originalCreate;
      URL.revokeObjectURL = originalRevoke;
    }
  });
});
