package com.bankrun.simulation.internal.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class CustomerGeneratorTests {

    /** Regression guard for (seed 42, n 1000). Changing it breaks replay of every stored run. */
    private static final String PINNED_SHA256 = "a28b1486eaa71863716022f545c5f46720306cf0157b91686fbf2e7873049cbb";

    private static GeneratedCustomers generate(long seed, int n) {
        return CustomerGenerator.generate(new SplittableRandom(seed), n);
    }

    @Test
    void sameSeedGivesIdenticalArrays() {
        GeneratedCustomers a = generate(7, 5_000);
        GeneratedCustomers b = generate(7, 5_000);

        assertThat(b.segment()).containsExactly(a.segment());
        assertThat(b.opening()).containsExactly(a.opening());
        assertThat(b.degree()).containsExactly(a.degree());
        assertThat(b.total()).isEqualTo(a.total());
    }

    @Test
    void differentSeedGivesDifferentArrays() {
        GeneratedCustomers a = generate(7, 5_000);
        GeneratedCustomers b = generate(8, 5_000);

        assertThat(Arrays.equals(a.opening(), b.opening())).isFalse();
        assertThat(Arrays.equals(a.degree(), b.degree())).isFalse();
        assertThat(Arrays.equals(a.segment(), b.segment())).isFalse();
    }

    @Test
    void everyBalanceAndDegreeIsWithinItsSegmentBounds() {
        GeneratedCustomers customers = generate(42, 100_000);

        for (int i = 0; i < customers.size(); i++) {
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
        }
    }

    @Test
    void segmentCountsSumToNAndFollowTheDefaultMix() {
        int n = 100_000;
        GeneratedCustomers customers = generate(42, n);
        int[] counts = new int[Segment.values().length];
        for (byte code : customers.segment()) {
            counts[code]++;
        }

        assertThat(Arrays.stream(counts).sum()).isEqualTo(n);
        assertThat(counts[Segment.RETAIL.code()]).isBetween(89_000, 91_000);
        assertThat(counts[Segment.SME.code()]).isBetween(7_500, 8_500);
        assertThat(counts[Segment.CORPORATE.code()]).isBetween(1_700, 2_300);
    }

    @Test
    void totalIsTheExactSumOfOpeningBalances() {
        GeneratedCustomers customers = generate(42, 10_000);
        long sum = 0;
        for (long balance : customers.opening()) {
            sum = Math.addExact(sum, balance);
        }

        assertThat(customers.total()).isEqualTo(sum);
        assertThat(customers.size()).isEqualTo(10_000);
    }

    @Test
    void drawsSegmentBucketBalanceDegreeInOrderAndNothingElse() {
        int n = 500;
        SplittableRandom used = new SplittableRandom(3);
        GeneratedCustomers customers = CustomerGenerator.generate(used, n);

        SplittableRandom replay = new SplittableRandom(3);
        for (int i = 0; i < n; i++) {
            long r = replay.nextLong(1_000_000);
            long bucket = replay.nextLong(100);
            long lo;
            long hi;
            long degreeLo;
            long degreeHi;
            if (r < 900_000) {
                lo = bucket < 60 ? 10_000 : bucket < 90 ? 500_001 : 5_000_001;
                hi = bucket < 60 ? 500_000 : bucket < 90 ? 5_000_000 : 30_000_000;
                degreeLo = 1;
                degreeHi = 10;
            } else if (r < 980_000) {
                lo = 5_000_000;
                hi = 200_000_000;
                degreeLo = 3;
                degreeHi = 20;
            } else {
                lo = 100_000_000;
                hi = 2_000_000_000;
                degreeLo = 10;
                degreeHi = 50;
            }
            assertThat(customers.opening()[i]).isEqualTo(lo + replay.nextLong(hi - lo + 1));
            assertThat((long) customers.degree()[i]).isEqualTo(degreeLo + replay.nextLong(degreeHi - degreeLo + 1));
        }
        assertThat(used.nextLong()).isEqualTo(replay.nextLong());
    }

    @Test
    void rejectsCountsOutsideTheSupportedRange() {
        assertThatThrownBy(() -> generate(1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> generate(1, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> generate(1, CustomerGenerator.MAX_CUSTOMERS + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void canonicalOutputForSeed42IsPinned() throws NoSuchAlgorithmException {
        GeneratedCustomers customers = generate(42, 1_000);
        StringBuilder canonical = new StringBuilder();
        for (int i = 0; i < customers.size(); i++) {
            canonical.append(i).append('|')
                    .append(Segment.fromCode(customers.segment()[i]).name()).append('|')
                    .append(customers.opening()[i]).append('|')
                    .append(customers.degree()[i]).append('\n');
        }
        canonical.append("total|").append(customers.total());

        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));

        assertThat(HexFormat.of().formatHex(digest)).isEqualTo(PINNED_SHA256);
    }
}
