/*
 * Hand-written mirror of the backend's JSON records (see docs/milestones/M4-plan.md, decision 1).
 * Money is integer minor units (`...Minor`) plus `currency`; ratios are 6-decimal strings. The UI never
 * does arithmetic on either: it only formats them (see format.ts).
 */

/** Ratio as the API renders it, e.g. "0.033000". */
export type RateString = string;

export interface Scenario {
  id: number;
  code: string | null;
  name: string;
  description: string | null;
  builtIn: boolean;
  paramsSha256: string;
  params: ScenarioParams;
}

export interface ScenarioParams {
  schemaVersion: number;
  code?: string | null;
  name: string;
  description?: string | null;
  defaultSeed: number;
  customers: number;
  durationHours: number;
  tickMinutes: number;
  currency: string;
  balanceSheet: {
    cashRatio: RateString;
    hqlaL1Ratio: RateString;
    hqlaL2aRatio: RateString;
    loansRatio: RateString;
  };
  behaviour: {
    baseRatePerHour: RateString;
    shocks: Shock[];
    contagionPerHour: RateString;
    contagionWindowHours: number;
    uninsuredPenaltyPerHour: RateString;
    segmentMultiplier: { RETAIL: RateString; SME: RateString; CORPORATE: RateString };
    withdrawFraction: { min: RateString; max: RateString };
  };
  policy: Policy;
}

export interface Shock {
  atHour: number;
  peakPerHour: RateString;
  decayHours: number;
}

export interface Policy {
  depositInsuranceCapMinor: number;
  centralBankFacility: { enabled: boolean; penaltyRate: RateString; toggleAtHour: number | null };
  withdrawalLimitPerDayMinor: number | null;
  withdrawalGate: {
    closeAtHour: number | null;
    closeWhenLcrBelow: RateString | null;
    reopenAfterHours: number | null;
  };
  depositRateRaise: { atHour: number | null; bps: number; reliefPerHourPerBp: RateString };
}

export interface StartRunRequest {
  seed?: number | null;
  customers?: number | null;
  durationHours?: number | null;
  policy?: Policy | null;
}

export interface StartRunResponse {
  runId: number;
  scenarioId: number;
  seed: number;
  customers: number;
  durationHours: number;
  statusUrl: string;
  streamUrl: string;
  reportUrl: string;
}

export type RunStatus = 'QUEUED' | 'RUNNING' | 'COMPLETED' | 'ABORTED' | 'ERROR';
export type RunOutcome = 'SURVIVED' | 'FAILED';

export interface RunView {
  runId: number;
  scenarioId: number;
  seed: number;
  customers: number;
  durationSimSeconds: number;
  status: RunStatus;
  outcome: RunOutcome | null;
  failureReason: string | null;
  failedAtSimTime: number | null;
  bankId: number | null;
  simTime: number;
  snapshotCount: number;
  resultSha256: string | null;
  errorCode: string | null;
}

/** One hourly SSE `snapshot` event (backend record RunSnapshotTaken). */
export interface RunSnapshot {
  runId: number;
  simTime: number;
  bankStatus: string;
  currency: string;
  depositsMinor: number;
  insuredDepositsMinor: number;
  uninsuredDepositsMinor: number;
  cashMinor: number;
  hqlaL1Minor: number;
  hqlaL2aMinor: number;
  loansMinor: number;
  cbBorrowingMinor: number;
  realizedLossesMinor: number;
  equityMinor: number;
  hqlaAfterHaircutMinor: number;
  lcr: RateString | null;
  lcrCompliant: boolean;
  survivalHorizonHours: number;
  outflowShare: RateString | null;
  panicShare: RateString | null;
  outflowMinorSinceLast: number;
  withdrawalsSettledTotal: number;
  queueLen: number;
  gateClosed: boolean;
  centralBankFacilityEnabled: boolean;
}

/** SSE `end` event. */
export interface RunEnd {
  runId: number;
  status: RunStatus;
  outcome: RunOutcome | null;
}

export interface RunReport {
  runId: number;
  scenarioId: number;
  seed: number;
  customers: number;
  status: string;
  outcome: string | null;
  failureReason: string | null;
  failedAtSimTime: number | null;
  currency: string | null;
  initialDepositsMinor: number | null;
  finalDepositsMinor: number | null;
  totalWithdrawnMinor: number;
  outflowShareAt24h: RateString | null;
  outflowShareFinal: RateString | null;
  minLcr: RateString | null;
  minSurvivalHorizonHours: number | null;
  peakQueueLen: number | null;
  peakPanicShare: RateString | null;
  realizedLossesMinor: number | null;
  finalEquityMinor: number | null;
  withdrawalsSettled: number;
  snapshotCount: number;
  resultSha256: string | null;
}

export interface Liquidity {
  bankId: number;
  currency: string;
  status: string;
  failureReason: string | null;
  failedAt: string | null;
  cashMinor: number;
  hqlaL1Minor: number;
  hqlaL2aMinor: number;
  loansMinor: number;
  totalAssetsMinor: number;
  customerDepositsMinor: number;
  insuredDepositsMinor: number;
  uninsuredDepositsMinor: number;
  cbBorrowingMinor: number;
  realizedLossesMinor: number;
  equityMinor: number;
  hqlaAfterHaircutMinor: number;
  netOutflows30dMinor: number;
  lcr: RateString | null;
  lcrCompliant: boolean;
  survivalHorizonHours: number;
  survivalHorizonCapped: boolean;
  centralBankFacilityEnabled: boolean;
  cbPenaltyRate: RateString | null;
  depositInsuranceCapMinor: number;
  balanceSheetBalanced: boolean;
}

/** RFC 9457 problem body. */
export interface Problem {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
}

export interface StartExperimentRequest {
  scenarioId: number;
  seeds: number;
  customers: number;
  insuranceCapsMinor: number[];
  contagionPerHour: RateString[];
}

export type ExperimentStatus = 'RUNNING' | 'COMPLETED' | 'ERROR' | 'ABORTED';

export interface ExperimentCell {
  capMinor: number;
  contagionPerHour: RateString;
  completed: number;
  survived: number;
  survivalProbability: RateString | null;
  uninsuredShare: RateString | null;
}

export interface ExperimentView {
  id: number;
  scenarioId: number;
  status: ExperimentStatus;
  totalRuns: number;
  completedRuns: number;
  seeds: number;
  customers: number;
  currency: string;
  insuranceCapsMinor: number[];
  contagionPerHour: RateString[];
  cells: ExperimentCell[];
}
