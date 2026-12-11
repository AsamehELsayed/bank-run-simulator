import { HttpErrorResponse } from '@angular/common/http';
import { ChangeDetectionStrategy, Component, OnInit, computed, inject, input, signal } from '@angular/core';
import { takeUntilDestroyed, toObservable } from '@angular/core/rxjs-interop';
import { Router } from '@angular/router';
import { EMPTY, catchError, exhaustMap, switchMap, takeWhile, tap, throwError, timer } from 'rxjs';
import { BankrunApi, problemMessage } from '../api/bankrun-api';
import { formatMinor, formatPercent } from '../api/format';
import { ExperimentCell, ExperimentView, RateString, Scenario } from '../api/models';
import { INSURANCE_CAPS_MINOR } from '../builder/scenario-builder';

export const CONTAGION_CHOICES: readonly RateString[] = ['0.000000', '0.010000', '0.020000', '0.033000', '0.050000', '0.080000'];

export const POLL_MS = 1000;

/** Survival heatmap: insurance cap (columns) x contagion (rows). Every figure comes from the API. */
@Component({
  selector: 'app-experiment',
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './experiment.html',
  styleUrl: './experiment.scss',
})
export class ExperimentPage implements OnInit {
  /** Set when the route is /experiments/:id, so a reload keeps showing the same experiment. */
  readonly id = input<string>();

  private readonly api = inject(BankrunApi);
  private readonly router = inject(Router);

  protected readonly capChoices = INSURANCE_CAPS_MINOR;
  protected readonly contagionChoices = CONTAGION_CHOICES;
  protected readonly fmt = { formatMinor, formatPercent };

  protected readonly scenarios = signal<Scenario[]>([]);
  protected readonly scenarioId = signal<number | null>(null);
  protected readonly seeds = signal(5);
  protected readonly customers = signal(2000);
  protected readonly caps = signal<number[]>([...INSURANCE_CAPS_MINOR]);
  protected readonly contagions = signal<RateString[]>(['0.010000', '0.033000', '0.050000']);
  protected readonly submitting = signal(false);
  protected readonly error = signal<string | null>(null);
  /** Kept apart from `error`, so a successful poll never hides why a start was refused. */
  protected readonly pollError = signal<string | null>(null);
  protected readonly experiment = signal<ExperimentView | null>(null);
  private attempt: { fingerprint: string; key: string } | null = null;

  /** Polls the experiment of the current route until it stops running; follows the route to the next one. */
  constructor() {
    toObservable(this.id)
      .pipe(
        switchMap((id) =>
          id === undefined
            ? EMPTY
            : timer(0, POLL_MS).pipe(
                exhaustMap(() =>
                  this.api.experiment(Number(id)).pipe(
                    // a network blip or a 5xx is retried on the next tick; a 4xx will not get better
                    catchError((e: HttpErrorResponse) => {
                      this.pollError.set(problemMessage(e));
                      if (e.status >= 400 && e.status < 500) {
                        return throwError(() => e);
                      }
                      return EMPTY;
                    }),
                  ),
                ),
                tap(() => this.pollError.set(null)),
                takeWhile((e) => e.status === 'RUNNING', true),
                catchError(() => EMPTY),
              ),
        ),
        takeUntilDestroyed(),
      )
      .subscribe((e) => this.show(e));
  }

  /** Renders a polled view; the first one of an experiment also puts its inputs back into the form. */
  private show(e: ExperimentView): void {
    if (this.experiment()?.id !== e.id) {
      this.scenarioId.set(e.scenarioId);
      this.seeds.set(e.seeds);
      this.customers.set(e.customers);
      this.caps.set(e.insuranceCapsMinor);
      this.contagions.set(e.contagionPerHour);
    }
    this.experiment.set(e);
  }

  protected readonly currency = computed(
    () => this.scenarios().find((s) => s.id === this.scenarioId())?.params.currency,
  );
  protected readonly canStart = computed(
    () =>
      this.scenarioId() !== null &&
      this.caps().length > 0 &&
      this.contagions().length > 0 &&
      Number.isInteger(this.seeds()) &&
      Number.isInteger(this.customers()) &&
      !this.submitting(),
  );
  protected readonly rows = computed(() => {
    const e = this.experiment();
    if (!e) return [];
    return e.contagionPerHour.map((contagion) => ({
      contagion,
      cells: e.insuranceCapsMinor.map((cap) =>
        e.cells.find((c) => c.capMinor === cap && c.contagionPerHour === contagion),
      ),
    }));
  });

  ngOnInit(): void {
    this.api.scenarios().subscribe({
      next: (list) => {
        this.scenarios.set(list);
        if (list.length && this.scenarioId() === null) this.scenarioId.set(list[0].id);
      },
      error: (e) => this.error.set(problemMessage(e)),
    });
  }

  /** The measured uninsured share of a cap, taken from any measured cell of that column. */
  protected uninsured(capMinor: number): RateString | null {
    return this.experiment()?.cells.find((c) => c.capMinor === capMinor && c.uninsuredShare !== null)?.uninsuredShare ?? null;
  }

  protected title(c: ExperimentCell): string {
    return `${c.survived} of ${c.completed} runs survived`;
  }

  protected toggle<T>(list: T[], value: T, on: boolean, order: readonly T[]): T[] {
    return order.filter((v) => (v === value ? on : list.includes(v)));
  }

  protected setCap(cap: number, on: boolean): void {
    this.caps.set(this.toggle(this.caps(), cap, on, this.capChoices));
  }

  protected setContagion(rate: RateString, on: boolean): void {
    this.contagions.set(this.toggle(this.contagions(), rate, on, this.contagionChoices));
  }

  protected start(): void {
    const scenarioId = this.scenarioId();
    if (scenarioId === null || !this.canStart()) return;
    const body = {
      scenarioId,
      seeds: this.seeds(),
      customers: this.customers(),
      insuranceCapsMinor: this.caps(),
      contagionPerHour: this.contagions(),
    };
    // a retry of the same form reuses the key, so a lost response cannot start a second experiment
    const fingerprint = JSON.stringify(body);
    if (this.attempt?.fingerprint !== fingerprint) this.attempt = { fingerprint, key: crypto.randomUUID() };
    this.submitting.set(true);
    this.error.set(null);
    this.api.startExperiment(body, this.attempt.key).subscribe({
      next: (e) => {
        this.attempt = null;
        this.submitting.set(false);
        this.error.set(null);
        this.router.navigate(['/experiments', e.id]);
      },
      error: (e) => {
        this.error.set(problemMessage(e));
        this.submitting.set(false);
      },
    });
  }
}
