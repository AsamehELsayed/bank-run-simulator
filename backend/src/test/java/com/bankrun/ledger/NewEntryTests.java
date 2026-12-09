package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.common.Money;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class NewEntryTests {

    private static NewPosting p(long id, long amount) {
        return new NewPosting(id, Money.of(amount, "EGP"));
    }

    private static NewEntry entry(String key, String by, List<NewPosting> postings) {
        return new NewEntry(1L, EntryKind.DEPOSIT, key, by, postings, null, null);
    }

    private static final List<NewPosting> OK = List.of(p(1, 100), p(2, -100));

    @Test
    void validEntryConstructs() {
        NewEntry e = NewEntry.of(1L, EntryKind.DEPOSIT, "k-1", "tester", p(1, 100), p(2, -100));
        assertThat(e.postings()).hasSize(2);
        assertThat(e.simRunId()).isNull();
        assertThat(e.simTime()).isNull();
    }

    @Test
    void emptyKeyRejected() {
        assertThatThrownBy(() -> entry("", "t", OK)).isInstanceOf(InvalidEntryException.class);
    }

    @Test
    void nullKeyRejected() {
        assertThatThrownBy(() -> entry(null, "t", OK)).isInstanceOf(InvalidEntryException.class);
    }

    @Test
    void tooLongKeyRejected() {
        assertThatThrownBy(() -> entry("a".repeat(301), "t", OK)).isInstanceOf(InvalidEntryException.class);
        assertThat(entry("a".repeat(300), "t", OK)).isNotNull();
    }

    @Test
    void nonPrintableKeyRejected() {
        assertThatThrownBy(() -> entry("a b", "t", OK)).isInstanceOf(InvalidEntryException.class);
        assertThatThrownBy(() -> entry("a\u007Fb", "t", OK)).isInstanceOf(InvalidEntryException.class);
        assertThatThrownBy(() -> entry("\u00E9", "t", OK)).isInstanceOf(InvalidEntryException.class);
    }

    @Test
    void blankCreatedByRejected() {
        assertThatThrownBy(() -> entry("k", "  ", OK)).isInstanceOf(InvalidEntryException.class);
        assertThatThrownBy(() -> entry("k", null, OK)).isInstanceOf(InvalidEntryException.class);
    }

    @Test
    void fewerThanTwoPostingsRejected() {
        assertThatThrownBy(() -> entry("k", "t", List.of())).isInstanceOf(InvalidEntryException.class);
        assertThatThrownBy(() -> entry("k", "t", List.of(p(1, 0)))).isInstanceOf(InvalidEntryException.class);
    }

    @Test
    void zeroAmountRejected() {
        assertThatThrownBy(() -> entry("k", "t", List.of(p(1, 0), p(2, 100), p(3, -100))))
                .isInstanceOf(InvalidEntryException.class);
    }

    @Test
    void duplicateAccountIdRejected() {
        assertThatThrownBy(() -> entry("k", "t", List.of(p(1, 100), p(1, -100))))
                .isInstanceOf(InvalidEntryException.class);
    }

    @Test
    void mixedCurrenciesRejected() {
        assertThatThrownBy(() -> entry("k", "t",
                List.of(p(1, 100), new NewPosting(2, Money.of(-100, "USD")))))
                .isInstanceOf(InvalidEntryException.class);
    }

    @Test
    void unbalancedRejected() {
        assertThatThrownBy(() -> entry("k", "t", List.of(p(1, 100), p(2, -99))))
                .isInstanceOf(InvalidEntryException.class);
    }

    @Test
    void overflowRejectedAsInvalidEntry() {
        assertThatThrownBy(() -> entry("k", "t",
                List.of(p(1, Long.MAX_VALUE), p(2, Long.MAX_VALUE), p(3, 5))))
                .isInstanceOf(InvalidEntryException.class);
    }

    @Test
    void postingsAreDefensivelyCopied() {
        List<NewPosting> src = new ArrayList<>(OK);
        NewEntry e = entry("k", "t", src);
        src.clear();
        assertThat(e.postings()).hasSize(2);
        assertThatThrownBy(() -> e.postings().add(p(3, 1))).isInstanceOf(UnsupportedOperationException.class);
    }
}
