import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { RunView } from '../api/models';
import { LiveRun } from './live-run';
import { EVENT_SOURCE_FACTORY } from './run-stream.service';
import { FakeEventSource, snapshot } from './testing';

const RUN: RunView = {
  runId: 4,
  scenarioId: 2,
  seed: 42,
  customers: 1000,
  durationSimSeconds: 48 * 3600,
  status: 'RUNNING',
  outcome: null,
  failureReason: null,
  failedAtSimTime: null,
  bankId: 77,
  simTime: 0,
  snapshotCount: 49,
  resultSha256: null,
  errorCode: null,
};

describe('LiveRun', () => {
  let fixture: ComponentFixture<LiveRun>;
  let http: HttpTestingController;
  let source: FakeEventSource;

  beforeEach(async () => {
    TestBed.configureTestingModule({
      imports: [LiveRun],
      providers: [
        provideRouter([]),
        provideHttpClient(),
        provideHttpClientTesting(),
        {
          provide: EVENT_SOURCE_FACTORY,
          useValue: (url: string) => (source = new FakeEventSource(url)) as unknown as EventSource,
        },
      ],
    });
    http = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(LiveRun);
    fixture.componentRef.setInput('id', '4');
    fixture.detectChanges();
    http.expectOne('/api/runs/4').flush(RUN);
    await fixture.whenStable();
  });

  it('opens the run stream and shows KPIs as the API sent them', async () => {
    expect(source.url).toBe('/api/runs/4/stream');
    source.open();
    source.emit('snapshot', snapshot(0));
    source.emit('snapshot', snapshot(3600, { depositsMinor: 98_765_432, lcr: '0.912345', lcrCompliant: false }));
    await fixture.whenStable();

    const text = (fixture.nativeElement as HTMLElement).textContent ?? '';
    expect(text).toContain('h1');
    expect(text).toContain('987,654.32 USD');
    expect(text).toContain('0.91');
    expect(fixture.nativeElement.querySelectorAll('app-line-chart').length).toBe(5);
    expect(fixture.nativeElement.querySelectorAll('app-line-chart path').length).toBeGreaterThan(0);
  });

  it('leaves a gap for a null LCR instead of plotting a crash to zero', async () => {
    source.emit('snapshot', snapshot(0));
    source.emit('snapshot', snapshot(3600, { lcr: null }));
    source.emit('snapshot', snapshot(7200));
    await fixture.whenStable();
    const lcrPath = (fixture.nativeElement as HTMLElement)
      .querySelectorAll('app-line-chart')[2].querySelector('path')!.getAttribute('d')!;
    expect(lcrPath.match(/M/g)?.length).toBe(2);
    expect(lcrPath).not.toContain('L');
  });

  it('shows "stream lost" when the browser gives up before the end event', async () => {
    source.fail(FakeEventSource.CLOSED);
    await fixture.whenStable();
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('Live stream lost');
  });

  it('on end shows the outcome, re-reads the run and links report and balance sheet', async () => {
    source.emit('snapshot', snapshot(0));
    source.emit('end', { runId: 4, status: 'COMPLETED', outcome: 'FAILED' });
    await fixture.whenStable();
    http.expectOne('/api/runs/4').flush({ ...RUN, status: 'COMPLETED', outcome: 'FAILED', failureReason: 'ILLIQUID' });
    await fixture.whenStable();

    const el = fixture.nativeElement as HTMLElement;
    expect(el.textContent).toContain('FAILED');
    expect(el.textContent).toContain('ILLIQUID');
    const links = Array.from(el.querySelectorAll('nav.links a')).map((a) => a.getAttribute('href'));
    expect(links).toEqual(['/runs/4/report', '/banks/77']);
  });
});
