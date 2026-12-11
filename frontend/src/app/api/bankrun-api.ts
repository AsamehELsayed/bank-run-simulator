import { HttpClient, HttpErrorResponse, HttpHeaders } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';
import {
  ExperimentView,
  Liquidity,
  Problem,
  RunReport,
  RunView,
  Scenario,
  ScenarioParams,
  StartExperimentRequest,
  StartRunRequest,
  StartRunResponse,
} from './models';

/** Typed client of the backend REST API. Money-moving calls take an explicit Idempotency-Key. */
@Injectable({ providedIn: 'root' })
export class BankrunApi {
  private readonly http = inject(HttpClient);

  scenarios(): Observable<Scenario[]> {
    return this.http.get<Scenario[]>('/api/scenarios');
  }

  scenario(id: number): Observable<Scenario> {
    return this.http.get<Scenario>(`/api/scenarios/${id}`);
  }

  createScenario(params: ScenarioParams): Observable<Scenario> {
    return this.http.post<Scenario>('/api/scenarios', params);
  }

  startRun(scenarioId: number, body: StartRunRequest, idempotencyKey: string): Observable<StartRunResponse> {
    return this.http.post<StartRunResponse>(`/api/scenarios/${scenarioId}/runs`, body, {
      headers: new HttpHeaders({ 'Idempotency-Key': idempotencyKey }),
    });
  }

  run(runId: number): Observable<RunView> {
    return this.http.get<RunView>(`/api/runs/${runId}`);
  }

  report(runId: number): Observable<RunReport> {
    return this.http.get<RunReport>(`/api/runs/${runId}/report`);
  }

  liquidity(bankId: number): Observable<Liquidity> {
    return this.http.get<Liquidity>(`/api/banks/${bankId}/liquidity`);
  }

  startExperiment(body: StartExperimentRequest, idempotencyKey: string): Observable<ExperimentView> {
    return this.http.post<ExperimentView>('/api/experiments', body, {
      headers: new HttpHeaders({ 'Idempotency-Key': idempotencyKey }),
    });
  }

  experiment(experimentId: number): Observable<ExperimentView> {
    return this.http.get<ExperimentView>(`/api/experiments/${experimentId}`);
  }

  streamUrl(runId: number): string {
    return `/api/runs/${runId}/stream`;
  }
}

/** Human message from an HTTP error: the ProblemDetail `detail` when there is one. */
export function problemMessage(error: unknown): string {
  if (error instanceof HttpErrorResponse) {
    const body = error.error as Problem | null;
    if (body && typeof body === 'object' && body.detail) {
      return body.detail;
    }
    if (error.status === 0) {
      return 'The API is not reachable. Is the backend running?';
    }
    return `${error.status} ${error.statusText}`;
  }
  return String(error);
}
