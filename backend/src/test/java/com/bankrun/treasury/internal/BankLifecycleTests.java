package com.bankrun.treasury.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.treasury.BankStatus;
import com.bankrun.treasury.FailureReason;
import org.junit.jupiter.api.Test;

class BankLifecycleTests {

    @Test
    void notCoveringIsIlliquidWhateverTheEquity() {
        assertThat(BankLifecycle.assess(false, 1_000)).contains(FailureReason.ILLIQUID);
        assertThat(BankLifecycle.assess(false, 0)).contains(FailureReason.ILLIQUID);
        assertThat(BankLifecycle.assess(false, -5)).contains(FailureReason.ILLIQUID);
    }

    @Test
    void coveringWithZeroOrNegativeEquityIsInsolvent() {
        assertThat(BankLifecycle.assess(true, 0)).contains(FailureReason.INSOLVENT);
        assertThat(BankLifecycle.assess(true, -643)).contains(FailureReason.INSOLVENT);
    }

    @Test
    void coveringWithPositiveEquitySurvives() {
        assertThat(BankLifecycle.assess(true, 1)).isEmpty();
        assertThat(BankLifecycle.assess(true, 1778)).isEmpty();
    }

    @Test
    void operatingBecomesFailedForEveryReason() {
        for (FailureReason reason : FailureReason.values()) {
            assertThat(BankLifecycle.transition(BankStatus.OPERATING, reason)).isEqualTo(BankStatus.FAILED);
        }
    }

    @Test
    void failedIsTerminalForEveryReason() {
        for (FailureReason reason : FailureReason.values()) {
            assertThatThrownBy(() -> BankLifecycle.transition(BankStatus.FAILED, reason))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void nullArgumentsAreRejected() {
        assertThatThrownBy(() -> BankLifecycle.transition(null, FailureReason.ILLIQUID))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BankLifecycle.transition(BankStatus.OPERATING, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
