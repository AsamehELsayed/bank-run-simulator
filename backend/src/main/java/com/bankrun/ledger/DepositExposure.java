package com.bankrun.ledger;

import com.bankrun.common.Money;

/** Customer deposits split per account into insured (up to the cap) and uninsured parts. */
public record DepositExposure(long bankId, Money cap, Money total, Money insured, Money uninsured, long accounts) {}
