package com.bankrun.simulation.internal.engine;

import com.bankrun.simulation.RunSnapshotTaken;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The canonical text of a run (M3 plan D9). Two runs are "identical" when this text is. Run, bank and account ids
 * and wall-clock times are deliberately left out.
 */
final class RunFingerprint {

    private final StringBuilder text = new StringBuilder();

    RunFingerprint(String paramsSha256, long seed, int customers, long durationSimSeconds, int tickSimSeconds) {
        line("V1", paramsSha256, seed, customers, durationSimSeconds, tickSimSeconds);
    }

    void tick(int t, int deciders, int settledCount, long settledMinor, int rejectedCount, int queueLen) {
        line("T", t, deciders, settledCount, settledMinor, rejectedCount, queueLen);
    }

    void snapshot(RunSnapshotTaken s) {
        line("S", s.simTime(), s.bankStatus(), s.depositsMinor(), s.insuredDepositsMinor(),
                s.uninsuredDepositsMinor(), s.cashMinor(), s.hqlaL1Minor(), s.hqlaL2aMinor(), s.loansMinor(),
                s.cbBorrowingMinor(), s.realizedLossesMinor(), s.equityMinor(), s.hqlaAfterHaircutMinor(),
                s.lcr() == null ? "-" : s.lcr(), s.survivalHorizonHours(), s.outflowShare(), s.panicShare(),
                s.gateClosed(), s.centralBankFacilityEnabled());
    }

    void customer(int ordinal, long balanceMinor) {
        line("C", ordinal, balanceMinor);
    }

    void outcome(String outcome, String failureReason, Long failedAtSimTime) {
        line("O", outcome, failureReason == null ? "-" : failureReason,
                failedAtSimTime == null ? "-" : failedAtSimTime);
    }

    String canonical() {
        return text.toString();
    }

    String sha256() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void line(Object... fields) {
        if (!text.isEmpty()) {
            text.append('\n');
        }
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) {
                text.append('|');
            }
            text.append(fields[i]);
        }
    }
}
