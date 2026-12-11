import { RunSnapshot } from '../api/models';

/** Minimal EventSource stand-in for specs: emit() dispatches a named SSE event. */
export class FakeEventSource extends EventTarget {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSED = 2;
  readyState = 0;
  onopen: ((e: Event) => void) | null = null;
  onerror: ((e: Event) => void) | null = null;
  closed = false;

  constructor(readonly url: string) {
    super();
  }

  open(): void {
    this.readyState = 1;
    this.onopen?.(new Event('open'));
  }

  emit(name: string, data: unknown): void {
    this.dispatchEvent(new MessageEvent(name, { data: JSON.stringify(data) }));
  }

  fail(readyState: number): void {
    this.readyState = readyState;
    this.onerror?.(new Event('error'));
  }

  close(): void {
    this.closed = true;
    this.readyState = 2;
  }
}

export function snapshot(simTime: number, overrides: Partial<RunSnapshot> = {}): RunSnapshot {
  return {
    runId: 1,
    simTime,
    bankStatus: 'OPERATING',
    currency: 'USD',
    depositsMinor: 100_000_000,
    insuredDepositsMinor: 60_000_000,
    uninsuredDepositsMinor: 40_000_000,
    cashMinor: 5_000_000,
    hqlaL1Minor: 5_000_000,
    hqlaL2aMinor: 10_000_000,
    loansMinor: 87_000_000,
    cbBorrowingMinor: 0,
    realizedLossesMinor: 0,
    equityMinor: 7_000_000,
    hqlaAfterHaircutMinor: 13_500_000,
    lcr: '1.350000',
    lcrCompliant: true,
    survivalHorizonHours: 40,
    outflowShare: '0.010000',
    panicShare: '0.020000',
    outflowMinorSinceLast: 1_000_000,
    withdrawalsSettledTotal: 120,
    queueLen: 3,
    gateClosed: false,
    centralBankFacilityEnabled: false,
    ...overrides,
  };
}
