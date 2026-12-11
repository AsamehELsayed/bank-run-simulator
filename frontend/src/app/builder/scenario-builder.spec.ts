import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { Router, provideRouter } from '@angular/router';
import { vi } from 'vitest';
import { Scenario, ScenarioParams } from '../api/models';
import { ScenarioBuilder, behaviourChanged, customParams, leversFrom, policyFrom, validate } from './scenario-builder';

const PARAMS: ScenarioParams = {
  schemaVersion: 1,
  code: 'SVB_LIKE',
  name: 'SVB-like run',
  description: 'Uninsured-heavy bank',
  defaultSeed: 42,
  customers: 100000,
  durationHours: 48,
  tickMinutes: 5,
  currency: 'USD',
  balanceSheet: { cashRatio: '0.050000', hqlaL1Ratio: '0.050000', hqlaL2aRatio: '0.100000', loansRatio: '0.870000' },
  behaviour: {
    baseRatePerHour: '0.000020',
    shocks: [{ atHour: 0, peakPerHour: '0.002000', decayHours: 24 }],
    contagionPerHour: '0.033000',
    contagionWindowHours: 6,
    uninsuredPenaltyPerHour: '0.002000',
    segmentMultiplier: { RETAIL: '1.000000', SME: '1.500000', CORPORATE: '3.000000' },
    withdrawFraction: { min: '0.500000', max: '1.000000' },
  },
  policy: {
    depositInsuranceCapMinor: 25000000,
    centralBankFacility: { enabled: false, penaltyRate: '0.010000', toggleAtHour: null },
    withdrawalLimitPerDayMinor: null,
    withdrawalGate: { closeAtHour: null, closeWhenLcrBelow: null, reopenAfterHours: null },
    depositRateRaise: { atHour: null, bps: 0, reliefPerHourPerBp: '0.000002' },
  },
};

const SCENARIO: Scenario = {
  id: 4, code: 'SVB_LIKE', name: 'SVB-like run', description: 'Uninsured-heavy bank', builtIn: true,
  paramsSha256: 'x', params: PARAMS,
};

describe('scenario builder logic', () => {
  it('turns API rates into integer levers and back into identical strings', () => {
    const l = leversFrom(PARAMS);
    expect(l.contagionPpm).toBe(33000);
    expect(policyFrom(PARAMS.policy, l)).toEqual(PARAMS.policy);
    expect(behaviourChanged(PARAMS, l)).toBe(false);
  });

  it('sends policy levers as 6-decimal strings and minor units, never floats', () => {
    const l = { ...leversFrom(PARAMS), cbEnabled: true, cbPenaltyPpm: 25000, gateLcrBelowPpm: 800000,
      gateReopenAfterHours: 12, raiseBps: 150, raiseAtHour: 6, insuranceCapMinor: 100_000_000 };
    const policy = policyFrom(PARAMS.policy, l);
    expect(policy.centralBankFacility).toEqual({ enabled: true, penaltyRate: '0.025000', toggleAtHour: null });
    expect(policy.withdrawalGate).toEqual({ closeAtHour: null, closeWhenLcrBelow: '0.800000', reopenAfterHours: 12 });
    expect(policy.depositRateRaise).toEqual({ atHour: 6, bps: 150, reliefPerHourPerBp: '0.000002' });
    expect(policy.depositInsuranceCapMinor).toBe(100_000_000);
  });

  it('builds a custom scenario without the unique code when behaviour changes', () => {
    const l = { ...leversFrom(PARAMS), contagionPpm: 50000, shockPeakPpm: 4000 };
    expect(behaviourChanged(PARAMS, l)).toBe(true);
    const custom = customParams(PARAMS, l);
    expect('code' in custom).toBe(false);
    expect(custom.behaviour.contagionPerHour).toBe('0.050000');
    expect(custom.behaviour.shocks[0].peakPerHour).toBe('0.004000');
    expect(custom.name).toBe('SVB-like run (custom)');
  });

  it('validates the same ranges as the backend', () => {
    expect(validate(leversFrom(PARAMS))).toEqual([]);
    expect(validate({ ...leversFrom(PARAMS), customers: 0 })).toHaveLength(1);
    expect(validate({ ...leversFrom(PARAMS), durationHours: 200 })).toHaveLength(1);
    expect(validate({ ...leversFrom(PARAMS), seed: NaN })).toHaveLength(1);
    expect(validate({ ...leversFrom(PARAMS), raiseBps: 50, raiseAtHour: null })).toEqual(['Rate raise needs an hour']);
  });
});

describe('ScenarioBuilder', () => {
  let fixture: ComponentFixture<ScenarioBuilder>;
  let http: HttpTestingController;
  let navigate: ReturnType<typeof vi.spyOn>;

  beforeEach(async () => {
    TestBed.configureTestingModule({
      imports: [ScenarioBuilder],
      providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()],
    });
    http = TestBed.inject(HttpTestingController);
    navigate = vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    fixture = TestBed.createComponent(ScenarioBuilder);
    fixture.detectChanges();
    http.expectOne('/api/scenarios').flush([SCENARIO]);
    await fixture.whenStable();
  });

  afterEach(() => http.verify());

  function el(): HTMLElement {
    return fixture.nativeElement as HTMLElement;
  }

  it('starts a run with an Idempotency-Key and opens the live page', async () => {
    el().querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    const req = http.expectOne('/api/scenarios/4/runs');
    expect(req.request.headers.get('Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/);
    expect(req.request.body.seed).toBe(42);
    expect(req.request.body.policy.centralBankFacility.penaltyRate).toBe('0.010000');
    req.flush({ runId: 9, scenarioId: 4, seed: 42, customers: 100000, durationHours: 48,
      statusUrl: '', streamUrl: '', reportUrl: '' }, { status: 202, statusText: 'Accepted' });
    expect(navigate).toHaveBeenCalledWith(['/runs', 9]);
  });

  it('pre-selects the scenario and its insurance cap in the selects', () => {
    expect(el().querySelector<HTMLSelectElement>('select[name=scenario]')!.value).toBe('4');
    const cap = el().querySelector<HTMLSelectElement>('select[name=cap]')!;
    expect(cap.value).toBe('25000000');
    expect(cap.selectedOptions[0].textContent).toContain('250,000.00 USD');
  });

  it('reuses the Idempotency-Key when the same form is retried after a lost response', async () => {
    const submit = () => el().querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    submit();
    const first = http.expectOne('/api/scenarios/4/runs');
    first.error(new ProgressEvent('error'));
    await fixture.whenStable();
    submit();
    const second = http.expectOne('/api/scenarios/4/runs');
    expect(second.request.headers.get('Idempotency-Key')).toBe(first.request.headers.get('Idempotency-Key'));
    second.flush({ runId: 9 });
  });

  it('uses a new key once a lever changes', async () => {
    const submit = () => el().querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    submit();
    const first = http.expectOne('/api/scenarios/4/runs');
    first.error(new ProgressEvent('error'));
    await fixture.whenStable();
    const seed = el().querySelector<HTMLInputElement>('input[name=seed]')!;
    seed.value = '43';
    seed.dispatchEvent(new Event('input'));
    await fixture.whenStable();
    submit();
    const second = http.expectOne('/api/scenarios/4/runs');
    expect(second.request.headers.get('Idempotency-Key')).not.toBe(first.request.headers.get('Idempotency-Key'));
    second.flush({ runId: 10 });
  });

  it('creates the custom scenario once and retries the run on it with the same key', async () => {
    const contagion = el().querySelector<HTMLInputElement>('input[name=contagion]')!;
    contagion.value = '50000';
    contagion.dispatchEvent(new Event('input'));
    await fixture.whenStable();
    const submit = () => el().querySelector<HTMLButtonElement>('button[type=submit]')!.click();

    submit();
    const create = http.expectOne('/api/scenarios');
    expect(create.request.body.behaviour.contagionPerHour).toBe('0.050000');
    create.flush({ ...SCENARIO, id: 12, builtIn: false });
    const first = http.expectOne('/api/scenarios/12/runs');
    first.error(new ProgressEvent('error'));
    await fixture.whenStable();

    submit();
    http.expectNone('/api/scenarios');
    const second = http.expectOne('/api/scenarios/12/runs');
    expect(second.request.headers.get('Idempotency-Key')).toBe(first.request.headers.get('Idempotency-Key'));
    second.flush({ runId: 11 });
    expect(navigate).toHaveBeenCalledWith(['/runs', 11]);
  });

  it('disables Start while a field is invalid', async () => {
    const customers = el().querySelector<HTMLInputElement>('input[name=customers]')!;
    customers.value = '0';
    customers.dispatchEvent(new Event('input'));
    await fixture.whenStable();
    expect(el().querySelector<HTMLButtonElement>('button[type=submit]')!.disabled).toBe(true);
    expect(el().textContent).toContain('Customers must be a whole number');
  });

  it('shows the ProblemDetail of a refused start', async () => {
    el().querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    http.expectOne('/api/scenarios/4/runs').flush(
      { status: 503, detail: 'Another run is in progress.' },
      { status: 503, statusText: 'Service Unavailable' },
    );
    await fixture.whenStable();
    expect(el().querySelector('[role=alert]')?.textContent).toContain('Another run is in progress.');
  });
});
