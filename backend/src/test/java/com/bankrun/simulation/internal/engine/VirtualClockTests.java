package com.bankrun.simulation.internal.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class VirtualClockTests {

    private final VirtualClock clock = new VirtualClock(300, 172_800);

    @Test
    void countsTicks() {
        assertThat(clock.ticks()).isEqualTo(576);
        assertThat(new VirtualClock(60, 3_600).ticks()).isEqualTo(60);
        assertThat(new VirtualClock(900, 604_800).ticks()).isEqualTo(672);
    }

    @Test
    void mapsEachTickToItsEndInSimSeconds() {
        assertThat(clock.endOfTick(0)).isEqualTo(300);
        assertThat(clock.endOfTick(11)).isEqualTo(3_600);
        assertThat(clock.endOfTick(575)).isEqualTo(172_800);
        assertThatThrownBy(() -> clock.endOfTick(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> clock.endOfTick(576)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void detectsHourBoundaries() {
        assertThat(clock.isHourBoundary(0)).isTrue();
        assertThat(clock.isHourBoundary(3_300)).isFalse();
        assertThat(clock.isHourBoundary(3_600)).isTrue();
        assertThat(clock.isHourBoundary(3_900)).isFalse();
        assertThat(clock.isHourBoundary(172_800)).isTrue();
    }

    @Test
    void numbersVirtualDaysFromZero() {
        assertThat(clock.day(0)).isZero();
        assertThat(clock.day(86_399)).isZero();
        assertThat(clock.day(86_400)).isEqualTo(1);
        assertThat(clock.day(172_800)).isEqualTo(2);
    }

    @Test
    void rejectsInvalidArguments() {
        assertThatThrownBy(() -> new VirtualClock(0, 3_600)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new VirtualClock(-300, 3_600)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new VirtualClock(7, 3_600)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new VirtualClock(300, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new VirtualClock(300, 3_601)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> clock.isHourBoundary(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> clock.day(-1)).isInstanceOf(IllegalArgumentException.class);
    }
}
