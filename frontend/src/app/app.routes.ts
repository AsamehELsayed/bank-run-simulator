import { Routes } from '@angular/router';

export const routes: Routes = [
  {
    path: '',
    title: 'New run',
    loadComponent: () => import('./builder/scenario-builder').then((m) => m.ScenarioBuilder),
  },
  {
    path: 'runs/:id',
    title: 'Live run',
    loadComponent: () => import('./live/live-run').then((m) => m.LiveRun),
  },
  {
    path: 'runs/:id/report',
    title: 'Run report',
    loadComponent: () => import('./report/run-report').then((m) => m.RunReportPage),
  },
  {
    path: 'banks/:id',
    title: 'Balance sheet',
    loadComponent: () => import('./bank/balance-sheet').then((m) => m.BalanceSheet),
  },
  {
    path: 'experiments',
    title: 'Experiments',
    loadComponent: () => import('./experiment/experiment').then((m) => m.ExperimentPage),
  },
  {
    path: 'experiments/:id',
    title: 'Experiment',
    loadComponent: () => import('./experiment/experiment').then((m) => m.ExperimentPage),
  },
  { path: '**', redirectTo: '' },
];
