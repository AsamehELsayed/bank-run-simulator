import { HttpErrorResponse } from '@angular/common/http';
import { ChangeDetectionStrategy, Component, OnInit, inject, input, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { BankrunApi, problemMessage } from '../api/bankrun-api';
import { formatMinor, formatPercent, formatRatio, formatSimHour } from '../api/format';
import { RunReport } from '../api/models';

/** Final figures of a finished run, exactly as GET /api/runs/{id}/report returns them. */
@Component({
  selector: 'app-run-report',
  imports: [RouterLink],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <h2>Report — run #{{ id() }}</h2>
    @if (notFinished()) {
      <p class="muted">The run has not finished yet. <a [routerLink]="['/runs', id()]">Watch it live</a>.</p>
    } @else if (error()) {
      <p class="error">{{ error() }}</p>
    } @else if (report(); as r) {
      <p>
        <span class="chip" [class.good]="r.outcome === 'SURVIVED'" [class.bad]="r.outcome === 'FAILED'">
          {{ r.outcome ?? r.status }}</span>
        @if (r.failureReason) {
          <span class="muted"> {{ r.failureReason }} at {{ f.formatSimHour(r.failedAtSimTime ?? 0) }}</span>
        }
      </p>
      <div class="card">
        <table>
          <tbody>
            <tr><th>Scenario / seed / customers</th><td class="num">#{{ r.scenarioId }} / {{ r.seed }} / {{ r.customers }}</td></tr>
            <tr><th>Initial deposits</th><td class="num">{{ f.formatMinor(r.initialDepositsMinor, r.currency) }}</td></tr>
            <tr><th>Final deposits</th><td class="num">{{ f.formatMinor(r.finalDepositsMinor, r.currency) }}</td></tr>
            <tr><th>Total withdrawn</th><td class="num">{{ f.formatMinor(r.totalWithdrawnMinor, r.currency) }}</td></tr>
            <tr><th>Outflow share at 24 h</th><td class="num">{{ f.formatPercent(r.outflowShareAt24h) }}</td></tr>
            <tr><th>Outflow share final</th><td class="num">{{ f.formatPercent(r.outflowShareFinal) }}</td></tr>
            <tr><th>Minimum LCR</th><td class="num">{{ f.formatRatio(r.minLcr) }}</td></tr>
            <tr><th>Minimum survival horizon</th><td class="num">{{ r.minSurvivalHorizonHours ?? '—' }} h</td></tr>
            <tr><th>Peak queue</th><td class="num">{{ r.peakQueueLen ?? '—' }}</td></tr>
            <tr><th>Peak panic share</th><td class="num">{{ f.formatPercent(r.peakPanicShare) }}</td></tr>
            <tr><th>Fire-sale losses</th><td class="num">{{ f.formatMinor(r.realizedLossesMinor, r.currency) }}</td></tr>
            <tr><th>Final equity</th><td class="num">{{ f.formatMinor(r.finalEquityMinor, r.currency) }}</td></tr>
            <tr><th>Withdrawals settled</th><td class="num">{{ r.withdrawalsSettled }}</td></tr>
            <tr><th>Snapshots</th><td class="num">{{ r.snapshotCount }}</td></tr>
            <tr><th>Result SHA-256</th><td class="num hash">{{ r.resultSha256 ?? '—' }}</td></tr>
          </tbody>
        </table>
      </div>
      <p><a [routerLink]="['/runs', id()]">Back to the live charts</a></p>
    } @else {
      <p class="muted">Loading…</p>
    }
  `,
  styles: `.hash { font-family: ui-monospace, monospace; font-size: 0.75rem; word-break: break-all; }`,
})
export class RunReportPage implements OnInit {
  readonly id = input.required<string>();
  private readonly api = inject(BankrunApi);

  protected readonly report = signal<RunReport | null>(null);
  protected readonly notFinished = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly f = { formatMinor, formatPercent, formatRatio, formatSimHour };

  ngOnInit(): void {
    this.api.report(Number(this.id())).subscribe({
      next: (r) => this.report.set(r),
      error: (e) => {
        if (e instanceof HttpErrorResponse && e.status === 409) this.notFinished.set(true);
        else this.error.set(problemMessage(e));
      },
    });
  }
}
