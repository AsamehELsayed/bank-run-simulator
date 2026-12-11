import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { BalanceSheet } from './balance-sheet';

describe('BalanceSheet', () => {
  it('shows assets, liabilities and liquidity as the API returns them', async () => {
    TestBed.configureTestingModule({
      imports: [BalanceSheet],
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });
    const http = TestBed.inject(HttpTestingController);
    const fixture = TestBed.createComponent(BalanceSheet);
    fixture.componentRef.setInput('id', '7');
    fixture.detectChanges();
    http.expectOne('/api/banks/7/liquidity').flush({
      bankId: 7, currency: 'USD', status: 'FAILED', failureReason: 'ILLIQUID', failedAt: null,
      cashMinor: 0, hqlaL1Minor: 0, hqlaL2aMinor: 0, loansMinor: 87000000, totalAssetsMinor: 87000000,
      customerDepositsMinor: 41234567, insuredDepositsMinor: 30000000, uninsuredDepositsMinor: 11234567,
      cbBorrowingMinor: 0, realizedLossesMinor: 1234500, equityMinor: 45765433, hqlaAfterHaircutMinor: 0,
      netOutflows30dMinor: 5000000, lcr: '0.000000', lcrCompliant: false, survivalHorizonHours: 168,
      survivalHorizonCapped: true, centralBankFacilityEnabled: false, cbPenaltyRate: '0.010000',
      depositInsuranceCapMinor: 25000000, balanceSheetBalanced: true,
    });
    await fixture.whenStable();

    const text = (fixture.nativeElement as HTMLElement).textContent ?? '';
    expect(text).toContain('FAILED');
    expect(text).toContain('870,000.00 USD');
    expect(text).toContain('412,345.67 USD');
    expect(text).toContain('≥ 168 h');
    expect(text).toContain('1.00%');
    expect(text).not.toContain('NOT BALANCED');
  });
});
