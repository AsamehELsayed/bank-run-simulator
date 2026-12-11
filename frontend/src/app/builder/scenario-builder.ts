import { ChangeDetectionStrategy, Component, OnInit, computed, inject, signal } from '@angular/core';
import { Router } from '@angular/router';
import { Observable, map, of, switchMap } from 'rxjs';
import { BankrunApi, problemMessage } from '../api/bankrun-api';
import { formatMinor, formatPercent, ppmToRate, rateToPpm } from '../api/format';
import { Policy, Scenario, ScenarioParams, StartRunResponse } from '../api/models';

/** Insurance cap choices in minor units; the UI never converts major to minor units itself. */
export const INSURANCE_CAPS_MINOR: readonly number[] = [0, 25_000_000, 100_000_000, 10_000_000_000_000];

/** Lever state. Rates are integer millionths (ppm) so no float reaches the request body. */
export interface Levers {
  seed: number;
  customers: number;
  durationHours: number;
  contagionPpm: number;
  shockPeakPpm: number;
  uninsuredPenaltyPpm: number;
  cbEnabled: boolean;
  cbPenaltyPpm: number;
  cbToggleAtHour: number | null;
  insuranceCapMinor: number;
  gateLcrBelowPpm: number;
  gateReopenAfterHours: number | null;
  raiseBps: number;
  raiseAtHour: number | null;
}

export function leversFrom(p: ScenarioParams): Levers {
  return {
    seed: p.defaultSeed,
    customers: p.customers,
    durationHours: p.durationHours,
    contagionPpm: rateToPpm(p.behaviour.contagionPerHour),
    shockPeakPpm: p.behaviour.shocks.length ? rateToPpm(p.behaviour.shocks[0].peakPerHour) : 0,
    uninsuredPenaltyPpm: rateToPpm(p.behaviour.uninsuredPenaltyPerHour),
    cbEnabled: p.policy.centralBankFacility.enabled,
    cbPenaltyPpm: rateToPpm(p.policy.centralBankFacility.penaltyRate),
    cbToggleAtHour: p.policy.centralBankFacility.toggleAtHour,
    insuranceCapMinor: p.policy.depositInsuranceCapMinor,
    gateLcrBelowPpm: p.policy.withdrawalGate.closeWhenLcrBelow
      ? rateToPpm(p.policy.withdrawalGate.closeWhenLcrBelow)
      : 0,
    gateReopenAfterHours: p.policy.withdrawalGate.reopenAfterHours,
    raiseBps: p.policy.depositRateRaise.bps,
    raiseAtHour: p.policy.depositRateRaise.atHour,
  };
}

/** Policy override for POST /runs, built from the base policy so untouched fields keep their values. */
export function policyFrom(base: Policy, l: Levers): Policy {
  return {
    ...base,
    depositInsuranceCapMinor: l.insuranceCapMinor,
    centralBankFacility: { enabled: l.cbEnabled, penaltyRate: ppmToRate(l.cbPenaltyPpm), toggleAtHour: l.cbToggleAtHour },
    withdrawalGate: {
      ...base.withdrawalGate,
      closeWhenLcrBelow: l.gateLcrBelowPpm > 0 ? ppmToRate(l.gateLcrBelowPpm) : null,
      reopenAfterHours: l.gateLcrBelowPpm > 0 || base.withdrawalGate.closeAtHour !== null ? l.gateReopenAfterHours : null,
    },
    depositRateRaise: { ...base.depositRateRaise, bps: l.raiseBps, atHour: l.raiseBps > 0 ? l.raiseAtHour : null },
  };
}

/** True when a behaviour lever differs from the scenario: that needs a new scenario, not a run override. */
export function behaviourChanged(p: ScenarioParams, l: Levers): boolean {
  const d = leversFrom(p);
  return d.contagionPpm !== l.contagionPpm || d.shockPeakPpm !== l.shockPeakPpm
    || d.uninsuredPenaltyPpm !== l.uninsuredPenaltyPpm;
}

/** Full params of a custom scenario: the base with the behaviour levers applied, no code (codes are unique). */
export function customParams(p: ScenarioParams, l: Levers): ScenarioParams {
  const { code: _code, ...rest } = p;
  return {
    ...rest,
    name: `${p.name} (custom)`,
    behaviour: {
      ...p.behaviour,
      contagionPerHour: ppmToRate(l.contagionPpm),
      uninsuredPenaltyPerHour: ppmToRate(l.uninsuredPenaltyPpm),
      shocks: p.behaviour.shocks.map((s, i) => (i === 0 ? { ...s, peakPerHour: ppmToRate(l.shockPeakPpm) } : s)),
    },
  };
}

/** Field errors; an empty list enables Start. Limits mirror the backend's ScenarioJson validation. */
export function validate(l: Levers): string[] {
  const errors: string[] = [];
  const int = (v: number | null, min: number, max: number, name: string) => {
    if (v === null) return;
    if (!Number.isInteger(v) || v < min || v > max) errors.push(`${name} must be a whole number from ${min} to ${max}`);
  };
  int(l.seed, 0, Number.MAX_SAFE_INTEGER, 'Seed');
  int(l.customers, 1, 1_000_000, 'Customers');
  int(l.durationHours, 1, 168, 'Duration');
  int(l.cbToggleAtHour, 0, 168, 'CB toggle hour');
  int(l.gateReopenAfterHours, 1, 168, 'Gate reopen hours');
  int(l.raiseAtHour, 0, 168, 'Rate raise hour');
  if (l.raiseBps > 0 && l.raiseAtHour === null) errors.push('Rate raise needs an hour');
  return errors;
}

@Component({
  selector: 'app-scenario-builder',
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './scenario-builder.html',
  styleUrl: './scenario-builder.scss',
})
export class ScenarioBuilder implements OnInit {
  private readonly api = inject(BankrunApi);
  private readonly router = inject(Router);

  protected readonly scenarios = signal<Scenario[]>([]);
  protected readonly selected = signal<Scenario | null>(null);
  protected readonly levers = signal<Levers | null>(null);
  protected readonly submitting = signal(false);
  private attempt: { fingerprint: string; key: string; customScenarioId: number | null } | null = null;
  protected readonly error = signal<string | null>(null);

  /** The presets, plus the scenario's own cap when it is not one of them. */
  protected capsFor(current: number): readonly number[] {
    return INSURANCE_CAPS_MINOR.includes(current) ? INSURANCE_CAPS_MINOR : [current, ...INSURANCE_CAPS_MINOR];
  }
  protected readonly errors = computed(() => {
    const l = this.levers();
    return l ? validate(l) : [];
  });
  protected readonly custom = computed(() => {
    const s = this.selected();
    const l = this.levers();
    return !!s && !!l && behaviourChanged(s.params, l);
  });
  protected readonly canStart = computed(() => !!this.levers() && this.errors().length === 0 && !this.submitting());
  protected readonly fmt = { formatMinor, formatPercent, ppmToRate };

  ngOnInit(): void {
    this.api.scenarios().subscribe({
      next: (list) => {
        this.scenarios.set(list);
        if (list.length) this.select(list[0].id);
      },
      error: (e) => this.error.set(problemMessage(e)),
    });
  }

  protected select(id: number | string): void {
    const s = this.scenarios().find((x) => x.id === Number(id)) ?? null;
    this.selected.set(s);
    this.levers.set(s ? leversFrom(s.params) : null);
  }

  protected set<K extends keyof Levers>(key: K, value: Levers[K]): void {
    const l = this.levers();
    if (l) this.levers.set({ ...l, [key]: value });
  }

  /** Text input -> integer or null; anything else becomes NaN, which validate() reports. */
  protected num(value: string): number {
    return value.trim() === '' ? NaN : Number(value);
  }

  protected optNum(value: string): number | null {
    return value.trim() === '' ? null : Number(value);
  }

  protected start(): void {
    const s = this.selected();
    const l = this.levers();
    if (!s || !l || !this.canStart()) return;
    this.submitting.set(true);
    this.error.set(null);
    // one attempt per form state: a retry of the same form reuses the key (and the custom scenario), so a
    // lost response cannot start a second run; any lever change starts a new attempt
    const fingerprint = JSON.stringify([s.id, l]);
    if (this.attempt?.fingerprint !== fingerprint) {
      this.attempt = { fingerprint, key: crypto.randomUUID(), customScenarioId: null };
    }
    const attempt = this.attempt;
    const body = { seed: l.seed, customers: l.customers, durationHours: l.durationHours, policy: policyFrom(s.params.policy, l) };
    const scenarioId$: Observable<number> = !behaviourChanged(s.params, l)
      ? of(s.id)
      : attempt.customScenarioId !== null
        ? of(attempt.customScenarioId)
        : this.api.createScenario(customParams(s.params, l)).pipe(
            map((created) => (attempt.customScenarioId = created.id)),
          );
    const key = attempt.key;
    scenarioId$
      .pipe(switchMap((id): Observable<StartRunResponse> => this.api.startRun(id, body, key)))
      .subscribe({
        next: (started) => this.router.navigate(['/runs', started.runId]),
        error: (e) => {
          this.error.set(problemMessage(e));
          this.submitting.set(false);
        },
      });
  }
}
