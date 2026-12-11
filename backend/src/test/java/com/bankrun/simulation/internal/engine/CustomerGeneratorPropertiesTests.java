package com.bankrun.simulation.internal.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.SplittableRandom;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;

class CustomerGeneratorPropertiesTests {

    @Property
    void noValueIsEverOutsideItsBounds(@ForAll long seed, @ForAll @IntRange(min = 1, max = 2_000) int n) {
        GeneratedCustomers customers = CustomerGenerator.generate(new SplittableRandom(seed), n);

        assertThat(customers.size()).isEqualTo(n);
        long total = 0;
        for (int i = 0; i < n; i++) {
            long balance = customers.opening()[i];
            int degree = customers.degree()[i];
            switch (Segment.fromCode(customers.segment()[i])) {
                case RETAIL -> {
                    assertThat(balance).isBetween(10_000L, 30_000_000L);
                    assertThat(degree).isBetween(1, 10);
                }
                case SME -> {
                    assertThat(balance).isBetween(5_000_000L, 200_000_000L);
                    assertThat(degree).isBetween(3, 20);
                }
                case CORPORATE -> {
                    assertThat(balance).isBetween(100_000_000L, 2_000_000_000L);
                    assertThat(degree).isBetween(10, 50);
                }
            }
            total = Math.addExact(total, balance);
        }
        assertThat(customers.total()).isEqualTo(total);
    }

    @Property
    void aSmallerPopulationIsAPrefixOfALargerOne(@ForAll long seed, @ForAll @IntRange(min = 1, max = 500) int n) {
        GeneratedCustomers small = CustomerGenerator.generate(new SplittableRandom(seed), n);
        GeneratedCustomers large = CustomerGenerator.generate(new SplittableRandom(seed), n + 100);

        assertThat(small.segment()).containsExactly(Arrays.copyOf(large.segment(), n));
        assertThat(small.opening()).containsExactly(Arrays.copyOf(large.opening(), n));
        assertThat(small.degree()).containsExactly(Arrays.copyOf(large.degree(), n));
    }
}
