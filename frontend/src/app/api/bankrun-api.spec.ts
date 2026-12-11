import { HttpErrorResponse, provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { BankrunApi, problemMessage } from './bankrun-api';
import { StartRunResponse } from './models';

describe('BankrunApi', () => {
  let api: BankrunApi;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    api = TestBed.inject(BankrunApi);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('starts a run with the Idempotency-Key header and the override body', () => {
    let response: StartRunResponse | undefined;
    api.startRun(3, { seed: 7, customers: 1000, durationHours: 24 }, 'key-1').subscribe((r) => (response = r));

    const req = http.expectOne('/api/scenarios/3/runs');
    expect(req.request.method).toBe('POST');
    expect(req.request.headers.get('Idempotency-Key')).toBe('key-1');
    expect(req.request.body).toEqual({ seed: 7, customers: 1000, durationHours: 24 });
    req.flush({
      runId: 11,
      scenarioId: 3,
      seed: 7,
      customers: 1000,
      durationHours: 24,
      statusUrl: '/api/runs/11',
      streamUrl: '/api/runs/11/stream',
      reportUrl: '/api/runs/11/report',
    });
    expect(response?.runId).toBe(11);
  });

  it('reads report and liquidity from their endpoints', () => {
    api.report(5).subscribe();
    api.liquidity(9).subscribe();
    http.expectOne('/api/runs/5/report').flush({});
    http.expectOne('/api/banks/9/liquidity').flush({});
  });

  it('surfaces the ProblemDetail detail of an error', () => {
    const error = new HttpErrorResponse({
      status: 503,
      statusText: 'Service Unavailable',
      error: { type: 'urn:bankrun:problem:simulation-busy', status: 503, detail: 'Another run is in progress.' },
    });
    expect(problemMessage(error)).toBe('Another run is in progress.');
    expect(problemMessage(new HttpErrorResponse({ status: 0 }))).toContain('not reachable');
  });
});
