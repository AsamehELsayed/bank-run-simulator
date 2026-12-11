import { TestBed } from '@angular/core/testing';
import { LineChart } from './line-chart';

describe('LineChart', () => {
  it('draws one path per series and shows the API labels, not computed numbers', async () => {
    const fixture = TestBed.createComponent(LineChart);
    fixture.componentRef.setInput('title', 'Deposits');
    fixture.componentRef.setInput('hours', 48);
    fixture.componentRef.setInput('threshold', 1);
    fixture.componentRef.setInput('series', [
      {
        name: 'LCR',
        color: 'red',
        points: [
          { hour: 0, y: 1.35, label: '1.35' },
          { hour: 1, y: 0.8, label: '0.80' },
        ],
      },
    ]);
    await fixture.whenStable();

    const el = fixture.nativeElement as HTMLElement;
    const d = el.querySelector('path')?.getAttribute('d') ?? '';
    expect(d.startsWith('M4.0,')).toBe(true);
    expect(d).toContain(' L');
    expect(el.querySelector('line.threshold')).not.toBeNull();
    expect(el.textContent).toContain('LCR: 0.80');
    expect(el.textContent).toContain('peak 1.35 at h0');
  });
});
