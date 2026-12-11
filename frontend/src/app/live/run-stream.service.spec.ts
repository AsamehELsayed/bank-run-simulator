import { TestBed } from '@angular/core/testing';
import { EVENT_SOURCE_FACTORY, RunStreamService } from './run-stream.service';
import { FakeEventSource, snapshot } from './testing';

describe('RunStreamService', () => {
  let sources: FakeEventSource[];
  let service: RunStreamService;

  beforeEach(() => {
    sources = [];
    TestBed.configureTestingModule({
      providers: [
        RunStreamService,
        {
          provide: EVENT_SOURCE_FACTORY,
          useValue: (url: string) => {
            const s = new FakeEventSource(url);
            sources.push(s);
            return s as unknown as EventSource;
          },
        },
      ],
    });
    service = TestBed.inject(RunStreamService);
  });

  it('collects snapshots in order and drops replays of hours already seen', () => {
    service.connect('/api/runs/1/stream');
    const source = sources[0];
    source.open();
    expect(service.state()).toBe('open');

    source.emit('snapshot', snapshot(0));
    source.emit('snapshot', snapshot(3600));
    source.emit('snapshot', snapshot(3600)); // replay after a reconnect
    source.emit('snapshot', snapshot(0));
    source.emit('snapshot', snapshot(7200, { queueLen: 9 }));

    expect(service.snapshots().map((s) => s.simTime)).toEqual([0, 3600, 7200]);
    expect(service.latest()?.queueLen).toBe(9);
  });

  it('closes the source on the end event and keeps the outcome', () => {
    service.connect('/api/runs/1/stream');
    const source = sources[0];
    source.emit('end', { runId: 1, status: 'COMPLETED', outcome: 'FAILED' });

    expect(service.end()?.outcome).toBe('FAILED');
    expect(source.closed).toBe(true);
    expect(service.state()).toBe('closed');
  });

  it('reports reconnecting while the browser retries, closed when it gives up', () => {
    service.connect('/api/runs/1/stream');
    const source = sources[0];
    source.fail(FakeEventSource.CONNECTING);
    expect(service.state()).toBe('reconnecting');
    source.fail(FakeEventSource.CLOSED);
    expect(service.state()).toBe('closed');
  });

  it('closes and reports a malformed frame instead of throwing', () => {
    service.connect('/api/runs/1/stream');
    const source = sources[0];
    source.dispatchEvent(new MessageEvent('snapshot', { data: '{not json' }));
    expect(service.state()).toBe('failed');
    expect(source.closed).toBe(true);
  });

  it('closes the stream when destroyed', () => {
    service.connect('/api/runs/1/stream');
    service.ngOnDestroy();
    expect(sources[0].closed).toBe(true);
  });
});
