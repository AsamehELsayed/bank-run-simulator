import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { afterEach, vi } from 'vitest';
import { ExperimentPage, POLL_MS } from './experiment';

const VIEW = {
  id: 7, scenarioId: 1, status: 'RUNNING', totalRuns: 4, completedRuns: 2, seeds: 2, customers: 2000,
  currency: 'USD', insuranceCapsMinor: [0, 25000000], contagionPerHour: ['0.033000'],
  cells: [
    { capMinor: 0, contagionPerHour: '0.033000', completed: 2, survived: 1, survivalProbability: '0.500000',
      uninsuredShare: '1.000000' },
    { capMinor: 25000000, contagionPerHour: '0.033000', completed: 0, survived: 0, survivalProbability: null,
      uninsuredShare: null },
  ],
};

describe('ExperimentPage', () => {
  afterEach(() => vi.useRealTimers());

  function setup(id?: string) {
    TestBed.configureTestingModule({
      imports: [ExperimentPage],
      providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()],
    });
    const http = TestBed.inject(HttpTestingController);
    const fixture = TestBed.createComponent(ExperimentPage);
    if (id) fixture.componentRef.setInput('id', id);
    fixture.detectChanges();
    http.expectOne('/api/scenarios').flush([{ id: 1, name: 'SVB-like', params: { currency: 'USD' } }]);
    return { http, fixture, el: fixture.nativeElement as HTMLElement };
  }

  it('polls while running, renders the API ratios and stops when completed', () => {
    vi.useFakeTimers();
    const { http, fixture, el } = setup('7');

    vi.advanceTimersByTime(0);
    http.expectOne('/api/experiments/7').flush(VIEW);
    fixture.detectChanges();
    const cells = el.querySelectorAll('.heatmap tbody td');
    expect(cells[0].textContent?.trim()).toBe('50.00%');
    expect(cells[1].textContent?.trim()).toBe('—');
    expect(el.textContent).toContain('uninsured 100.00%');
    expect(el.textContent).toContain('2 / 4 runs');
    // the form shows the inputs of the experiment on screen, not the defaults
    expect(el.querySelector<HTMLInputElement>('input[name="seeds"]')!.value).toBe('2');
    expect(el.querySelectorAll<HTMLInputElement>('input[name="cap"]:checked')).toHaveLength(2);

    vi.advanceTimersByTime(POLL_MS);
    http.expectOne('/api/experiments/7').flush({ ...VIEW, status: 'COMPLETED', completedRuns: 4 });
    vi.advanceTimersByTime(POLL_MS * 3);
    http.expectNone('/api/experiments/7');
  });

  it('keeps polling after a 5xx and gives up on a 404', () => {
    vi.useFakeTimers();
    const { http, fixture, el } = setup('7');

    vi.advanceTimersByTime(0);
    http.expectOne('/api/experiments/7').flush({}, { status: 500, statusText: 'Server Error' });
    vi.advanceTimersByTime(POLL_MS);
    http.expectOne('/api/experiments/7').flush(VIEW);
    fixture.detectChanges();
    expect(el.querySelector('[role="alert"]')).toBeNull();

    vi.advanceTimersByTime(POLL_MS);
    http.expectOne('/api/experiments/7').flush({ detail: 'gone' }, { status: 404, statusText: 'Not Found' });
    vi.advanceTimersByTime(POLL_MS * 3);
    http.expectNone('/api/experiments/7');
  });

  it('keeps a refused start on screen while the running experiment is polled', () => {
    vi.useFakeTimers();
    const { http, fixture, el } = setup('7');
    vi.advanceTimersByTime(0);
    http.expectOne('/api/experiments/7').flush(VIEW);
    fixture.detectChanges();

    el.querySelector('form')!.dispatchEvent(new Event('submit'));
    http.expectOne('/api/experiments').flush({ detail: 'busy' }, { status: 503, statusText: 'Busy' });
    vi.advanceTimersByTime(POLL_MS);
    http.expectOne('/api/experiments/7').flush(VIEW);
    fixture.detectChanges();

    expect(el.querySelector('[role="alert"]')?.textContent).toContain('busy');
  });

  it('posts the chosen grid with an Idempotency-Key and reuses it on retry', () => {
    const { http, fixture, el } = setup();
    const submit = () => {
      fixture.detectChanges();
      el.querySelector('form')!.dispatchEvent(new Event('submit'));
    };

    submit();
    const first = http.expectOne('/api/experiments');
    expect(first.request.body).toEqual({
      scenarioId: 1, seeds: 5, customers: 2000,
      insuranceCapsMinor: [0, 25_000_000, 100_000_000, 10_000_000_000_000],
      contagionPerHour: ['0.010000', '0.033000', '0.050000'],
    });
    first.flush({ detail: 'busy' }, { status: 503, statusText: 'Busy' });

    submit();
    const retry = http.expectOne('/api/experiments');
    expect(retry.request.headers.get('Idempotency-Key')).toBe(first.request.headers.get('Idempotency-Key'));
    expect(el.textContent).not.toContain('Starting');
  });
});
