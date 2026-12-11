import { Injectable, InjectionToken, OnDestroy, computed, inject, signal } from '@angular/core';
import { RunEnd, RunSnapshot } from '../api/models';

/** Creates the EventSource; a token so specs can hand in a fake. */
export const EVENT_SOURCE_FACTORY = new InjectionToken<(url: string) => EventSource>('EVENT_SOURCE_FACTORY', {
  providedIn: 'root',
  factory: () => (url: string) => new EventSource(url),
});

/** EventSource.CLOSED, spelled out so the service also loads where EventSource is undefined (jsdom). */
const READY_STATE_CLOSED = 2;

export type StreamState = 'idle' | 'connecting' | 'open' | 'reconnecting' | 'closed' | 'failed';

/**
 * Live feed of one run over SSE, held in signals. The browser reconnects by itself and sends Last-Event-ID
 * (the snapshot's simTime); the backend replays from there, and anything already seen is dropped here.
 * Provided per component, so leaving the page closes the stream.
 */
@Injectable()
export class RunStreamService implements OnDestroy {
  private readonly createSource = inject(EVENT_SOURCE_FACTORY);
  private source: EventSource | null = null;

  private readonly _snapshots = signal<readonly RunSnapshot[]>([]);
  private readonly _end = signal<RunEnd | null>(null);
  private readonly _state = signal<StreamState>('idle');

  readonly snapshots = this._snapshots.asReadonly();
  readonly end = this._end.asReadonly();
  readonly state = this._state.asReadonly();
  readonly latest = computed(() => {
    const all = this._snapshots();
    return all.length ? all[all.length - 1] : null;
  });

  connect(url: string): void {
    this.disconnect();
    this._snapshots.set([]);
    this._end.set(null);
    this._state.set('connecting');

    const source = this.createSource(url);
    this.source = source;
    source.onopen = () => this._state.set('open');
    source.addEventListener('snapshot', (event) =>
      this.guard(() => this.onSnapshot((event as MessageEvent<string>).data)));
    source.addEventListener('end', (event) =>
      this.guard(() => {
        this._end.set(JSON.parse((event as MessageEvent<string>).data) as RunEnd);
        this.disconnect();
      }));
    source.onerror = () => {
      if (this.source !== source) {
        return;
      }
      // CONNECTING: the browser is retrying with Last-Event-ID; CLOSED: it gave up (e.g. 404)
      this._state.set(source.readyState === READY_STATE_CLOSED ? 'closed' : 'reconnecting');
      if (source.readyState === READY_STATE_CLOSED) {
        this.source = null;
      }
    };
  }

  disconnect(): void {
    if (this.source) {
      this.source.close();
      this.source = null;
      this._state.set('closed');
    }
  }

  ngOnDestroy(): void {
    this.disconnect();
  }

  /** A malformed frame closes the stream with state 'failed' instead of throwing inside a listener. */
  private guard(handle: () => void): void {
    try {
      handle();
    } catch {
      this.disconnect();
      this._state.set('failed');
    }
  }

  private onSnapshot(data: string): void {
    const snapshot = JSON.parse(data) as RunSnapshot;
    const current = this._snapshots();
    const last = current.length ? current[current.length - 1].simTime : -1;
    if (snapshot.simTime > last) {
      this._snapshots.set([...current, snapshot]);
    }
  }
}
