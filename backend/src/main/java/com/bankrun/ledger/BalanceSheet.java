package com.bankrun.ledger;

import com.bankrun.common.Money;
import java.util.Currency;
import java.util.Map;

/**
 * Sum of natural balances per account type for one bank. Equity is net of realized losses and CB penalties.
 * Invariant 2: {@code assets == liabilities + equity}.
 */
public record BalanceSheet(long bankId, Currency currency, Map<AccountType, Money> totals) {

    public BalanceSheet {
        totals = Map.copyOf(totals);
    }

    /** Zero if the bank has no account of that type. */
    public Money total(AccountType type) {
        Money m = totals.get(type);
        return m != null ? m : Money.zero(currency);
    }

    public Money assets() {
        return total(AccountType.CASH_RESERVE).plus(total(AccountType.HQLA_L1)).plus(total(AccountType.HQLA_L2A))
                .plus(total(AccountType.LOANS));
    }

    public Money liabilities() {
        return total(AccountType.CUSTOMER_DEPOSIT).plus(total(AccountType.CB_BORROWING));
    }

    /** EQUITY - FIRE_SALE_LOSS - CB_PENALTY_EXPENSE; may be negative. */
    public Money equity() {
        return total(AccountType.EQUITY).minus(total(AccountType.FIRE_SALE_LOSS))
                .minus(total(AccountType.CB_PENALTY_EXPENSE));
    }

    public boolean balanced() {
        return assets().compareAmount(liabilities().plus(equity())) == 0;
    }
}
