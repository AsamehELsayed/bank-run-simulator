import { ChangeDetectionStrategy, Component, OnInit, inject, input, signal } from '@angular/core';
import { BankrunApi, problemMessage } from '../api/bankrun-api';
import { formatMinor, formatPercent, formatRatio } from '../api/format';
import { Liquidity } from '../api/models';

/** Bank balance sheet and liquidity, from GET /api/banks/{id}/liquidity. Totals come from the API. */
@Component({
  selector: 'app-balance-sheet',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <h2>Bank #{{ id() }} — balance sheet</h2>
    @if (error()) {
      <p class="error">{{ error() }}</p>
    } @else if (bank(); as b) {
      <p>
        <span class="chip" [class.good]="b.status === 'OPERATING'" [class.bad]="b.status !== 'OPERATING'">{{ b.status }}</span>
        @if (b.failureReason) { <span class="muted"> {{ b.failureReason }}</span> }
        @if (!b.balanceSheetBalanced) { <span class="chip bad">NOT BALANCED</span> }
      </p>
      <div class="grid">
        <div class="card">
          <h3>Assets</h3>
          <table><tbody>
            <tr><th>Cash reserve</th><td class="num">{{ f.formatMinor(b.cashMinor, b.currency) }}</td></tr>
            <tr><th>HQLA level 1</th><td class="num">{{ f.formatMinor(b.hqlaL1Minor, b.currency) }}</td></tr>
            <tr><th>HQLA level 2A</th><td class="num">{{ f.formatMinor(b.hqlaL2aMinor, b.currency) }}</td></tr>
            <tr><th>Loans</th><td class="num">{{ f.formatMinor(b.loansMinor, b.currency) }}</td></tr>
            <tr class="total"><th>Total assets</th><td class="num">{{ f.formatMinor(b.totalAssetsMinor, b.currency) }}</td></tr>
          </tbody></table>
        </div>
        <div class="card">
          <h3>Liabilities and equity</h3>
          <table><tbody>
            <tr><th>Customer deposits</th><td class="num">{{ f.formatMinor(b.customerDepositsMinor, b.currency) }}</td></tr>
            <tr><th>&nbsp;&nbsp;insured</th><td class="num">{{ f.formatMinor(b.insuredDepositsMinor, b.currency) }}</td></tr>
            <tr><th>&nbsp;&nbsp;uninsured</th><td class="num">{{ f.formatMinor(b.uninsuredDepositsMinor, b.currency) }}</td></tr>
            <tr><th>Central bank borrowing</th><td class="num">{{ f.formatMinor(b.cbBorrowingMinor, b.currency) }}</td></tr>
            <tr><th>Equity</th><td class="num">{{ f.formatMinor(b.equityMinor, b.currency) }}</td></tr>
            <tr><th>&nbsp;&nbsp;of which realised losses</th><td class="num">{{ f.formatMinor(b.realizedLossesMinor, b.currency) }}</td></tr>
          </tbody></table>
        </div>
        <div class="card">
          <h3>Liquidity</h3>
          <table><tbody>
            <tr><th>HQLA after haircut</th><td class="num">{{ f.formatMinor(b.hqlaAfterHaircutMinor, b.currency) }}</td></tr>
            <tr><th>Net outflows (30 d)</th><td class="num">{{ f.formatMinor(b.netOutflows30dMinor, b.currency) }}</td></tr>
            <tr><th>LCR</th><td class="num" [class.error]="!b.lcrCompliant">{{ f.formatRatio(b.lcr) }}</td></tr>
            <tr><th>Survival horizon</th><td class="num">{{ b.survivalHorizonCapped ? '≥ ' : '' }}{{ b.survivalHorizonHours }} h</td></tr>
            <tr><th>CB facility</th><td class="num">{{ b.centralBankFacilityEnabled ? 'on' : 'off' }}, penalty {{ f.formatPercent(b.cbPenaltyRate) }}</td></tr>
            <tr><th>Deposit insurance cap</th><td class="num">{{ f.formatMinor(b.depositInsuranceCapMinor, b.currency) }}</td></tr>
          </tbody></table>
        </div>
      </div>
    } @else {
      <p class="muted">Loading…</p>
    }
  `,
  styles: `h3 { margin: 0 0 8px; font-size: 1rem; } .total th, .total td { font-weight: 700; }`,
})
export class BalanceSheet implements OnInit {
  readonly id = input.required<string>();
  private readonly api = inject(BankrunApi);

  protected readonly bank = signal<Liquidity | null>(null);
  protected readonly error = signal<string | null>(null);
  protected readonly f = { formatMinor, formatPercent, formatRatio };

  ngOnInit(): void {
    this.api.liquidity(Number(this.id())).subscribe({
      next: (b) => this.bank.set(b),
      error: (e) => this.error.set(problemMessage(e)),
    });
  }
}
