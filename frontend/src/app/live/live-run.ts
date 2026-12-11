import {
  ChangeDetectionStrategy,
  Component,
  OnInit,
  computed,
  effect,
  inject,
  input,
  signal,
  untracked,
} from '@angular/core';
import { RouterLink } from '@angular/router';
import { BankrunApi, problemMessage } from '../api/bankrun-api';
import { formatMinor, formatPercent, formatRatio, formatSimHour } from '../api/format';
import { RunSnapshot, RunView } from '../api/models';
import { ChartSeries, LineChart } from './line-chart';
import { RunStreamService } from './run-stream.service';

const HOUR = 3600;

/** Rate string -> chart position only; null stays null so the chart shows a gap, not a fake zero. */
function geometry(rate: string | null): number | null {
  return rate === null ? null : Number(rate);
}

/** Live page of one run: KPI tiles and charts fed by the SSE stream. */
@Component({
  selector: 'app-live-run',
  imports: [LineChart, RouterLink],
  providers: [RunStreamService],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './live-run.html',
  styleUrl: './live-run.scss',
})
export class LiveRun implements OnInit {
  /** Route parameter `:id`. */
  readonly id = input.required<string>();

  private readonly api = inject(BankrunApi);
  protected readonly stream = inject(RunStreamService);

  protected readonly run = signal<RunView | null>(null);
  protected readonly error = signal<string | null>(null);

  protected readonly latest = this.stream.latest;
  protected readonly hours = computed(() => {
    const run = this.run();
    return run ? Math.floor(run.durationSimSeconds / HOUR) : 48;
  });
  protected readonly finished = computed(() => this.stream.end() !== null);
  protected readonly streamLost = computed(() => {
    const state = this.stream.state();
    return (state === 'closed' || state === 'failed') && this.stream.end() === null;
  });
  protected readonly outcome = computed(() => this.stream.end()?.outcome ?? this.run()?.outcome ?? null);

  protected readonly depositsChart = computed(() => [
    this.series('Deposits', 'var(--accent)', (s) => s.depositsMinor, (s) => formatMinor(s.depositsMinor, s.currency)),
  ]);
  protected readonly liquidityChart = computed(() => [
    this.series('Cash', 'var(--good)', (s) => s.cashMinor, (s) => formatMinor(s.cashMinor, s.currency)),
    this.series('HQLA after haircut', 'var(--warn)', (s) => s.hqlaAfterHaircutMinor,
      (s) => formatMinor(s.hqlaAfterHaircutMinor, s.currency)),
  ]);
  protected readonly lcrChart = computed(() => [
    this.series('LCR', 'var(--accent)', (s) => geometry(s.lcr), (s) => formatRatio(s.lcr)),
  ]);
  protected readonly panicChart = computed(() => [
    this.series('Panic share', 'var(--bad)', (s) => geometry(s.panicShare), (s) => formatPercent(s.panicShare)),
    this.series('Outflow share', 'var(--warn)', (s) => geometry(s.outflowShare),
      (s) => formatPercent(s.outflowShare)),
  ]);
  protected readonly queueChart = computed(() => [
    this.series('Queue', 'var(--muted)', (s) => s.queueLen, (s) => String(s.queueLen)),
  ]);

  protected readonly fmt = { formatMinor, formatPercent, formatRatio, formatSimHour };

  constructor() {
    // re-read the run when the stream ends: final status, outcome and failure reason
    effect(() => {
      if (this.stream.end()) {
        untracked(() => this.loadRun(Number(this.id())));
      }
    });
  }

  ngOnInit(): void {
    const runId = Number(this.id());
    this.loadRun(runId);
    this.stream.connect(this.api.streamUrl(runId));
  }

  private loadSeq = 0;

  /** Only the newest request may set the run, so a slow RUNNING reply cannot overwrite the final view. */
  private loadRun(runId: number): void {
    const seq = ++this.loadSeq;
    this.api.run(runId).subscribe({
      next: (run) => {
        if (seq === this.loadSeq) this.run.set(run);
      },
      error: (e) => this.error.set(problemMessage(e)),
    });
  }

  /** `geometry` only places the point; `label` is what the user reads. */
  private series(name: string, color: string, geometry: (s: RunSnapshot) => number | null,
                 label: (s: RunSnapshot) => string): ChartSeries {
    return {
      name,
      color,
      points: this.stream.snapshots().map((s) => ({ hour: Math.floor(s.simTime / HOUR), y: geometry(s), label: label(s) })),
    };
  }
}
