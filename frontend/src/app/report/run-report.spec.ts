import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { RunReportPage } from './run-report';

describe('RunReportPage', () => {
  async function render(flush: (http: HttpTestingController) => void): Promise<HTMLElement> {
    TestBed.configureTestingModule({
      imports: [RunReportPage],
      providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()],
    });
    const http = TestBed.inject(HttpTestingController);
    const fixture = TestBed.createComponent(RunReportPage);
    fixture.componentRef.setInput('id', '3');
    fixture.detectChanges();
    flush(http);
    await fixture.whenStable();
    return fixture.nativeElement as HTMLElement;
  }

  it('renders the API figures formatted, without computing any', async () => {
    const el = await render((http) =>
      http.expectOne('/api/runs/3/report').flush({
        runId: 3, scenarioId: 1, seed: 42, customers: 1000, status: 'COMPLETED', outcome: 'FAILED',
        failureReason: 'ILLIQUID', failedAtSimTime: 61200, currency: 'USD', initialDepositsMinor: 100000000,
        finalDepositsMinor: 41234567, totalWithdrawnMinor: 58765433, outflowShareAt24h: '0.412000',
        outflowShareFinal: '0.587654', minLcr: '0.000000', minSurvivalHorizonHours: 0, peakQueueLen: 812,
        peakPanicShare: '0.734000', realizedLossesMinor: 1234500, finalEquityMinor: -120000,
        withdrawalsSettled: 4123, snapshotCount: 18, resultSha256: 'abc',
      }),
    );
    const text = el.textContent ?? '';
    expect(text).toContain('FAILED');
    expect(text).toContain('ILLIQUID at h17');
    expect(text).toContain('412,345.67 USD');
    expect(text).toContain('41.20%');
    expect(text).toContain('-1,200.00 USD');
  });

  it('shows "not finished" on 409', async () => {
    const el = await render((http) =>
      http.expectOne('/api/runs/3/report').flush(
        { status: 409, detail: 'The run has not finished yet.' },
        { status: 409, statusText: 'Conflict' },
      ),
    );
    expect(el.textContent).toContain('has not finished yet');
    expect(el.querySelector('a')?.getAttribute('href')).toBe('/runs/3');
  });
});
