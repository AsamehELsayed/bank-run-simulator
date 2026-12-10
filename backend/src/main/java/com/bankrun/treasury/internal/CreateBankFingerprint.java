package com.bankrun.treasury.internal;

import com.bankrun.treasury.CreateBankCommand;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.StringJoiner;

/** SHA-256 (hex) of a canonical string of the create-bank payload: detects key reuse with a different payload. */
final class CreateBankFingerprint {

    private CreateBankFingerprint() {}

    /** {@code penalty} must already be normalised to scale 6. */
    static String of(CreateBankCommand c, BigDecimal penalty) {
        StringJoiner deposits = new StringJoiner(",");
        for (Long d : c.depositsMinor()) {
            deposits.add(Long.toString(d));
        }
        String canonical = c.name().length() + ":" + c.name() + "|" + c.currency().getCurrencyCode() + "|" + c.cashMinor() + "|"
                + c.hqlaL1Minor() + "|" + c.hqlaL2aMinor() + "|" + c.loansMinor() + "|"
                + c.depositInsuranceCapMinor() + "|" + c.centralBankFacilityEnabled() + "|"
                + penalty.toPlainString() + "|" + deposits;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
