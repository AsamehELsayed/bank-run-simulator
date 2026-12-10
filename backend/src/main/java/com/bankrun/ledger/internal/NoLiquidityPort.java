package com.bankrun.ledger.internal;

import com.bankrun.common.Money;
import com.bankrun.ledger.LiquidityPort;
import com.bankrun.ledger.LiquidityResult;
import java.util.Set;

/** Fallback when no {@link LiquidityPort} bean exists: reproduces the M1 behaviour exactly. */
final class NoLiquidityPort implements LiquidityPort {

    static final NoLiquidityPort INSTANCE = new NoLiquidityPort();

    private NoLiquidityPort() {}

    @Override
    public Set<Long> withdrawalLockSet(long bankId) {
        return Set.of();
    }

    @Override
    public boolean isFailed(long bankId) {
        return false;
    }

    @Override
    public LiquidityResult raiseCash(long bankId, Money shortfall, String journalKeyPrefix, String createdBy) {
        return LiquidityResult.UNSUPPORTED;
    }
}
