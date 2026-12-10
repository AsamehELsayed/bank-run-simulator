package com.bankrun.treasury;

/** The requested initial balance sheet is not acceptable (derived equity not positive, amounts overflow). */
public class InvalidBalanceSheetException extends TreasuryException {

    private static final long serialVersionUID = 1L;

    public InvalidBalanceSheetException(String message) {
        super(message);
    }
}
