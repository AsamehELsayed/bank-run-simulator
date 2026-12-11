package com.bankrun.treasury.internal.persistence;

import com.bankrun.treasury.BankStatus;
import com.bankrun.treasury.FailureReason;
import java.sql.Array;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JdbcClient access to {@code bank_treasury}. Mutating methods must run inside a transaction.
 * Lock order: account_balance rows first (by account id), then this row.
 */
@Repository
public class BankTreasuryRepository {

    private static final RowMapper<BankTreasuryRow> MAPPER = BankTreasuryRepository::map;

    private final JdbcClient jdbc;

    BankTreasuryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts a new OPERATING profile; a duplicate key or bank raises DuplicateKeyException. */
    public void insert(BankTreasuryRow row) {
        Long[] seeds = row.seedDepositAccountIds().toArray(new Long[0]);
        jdbc.sql("""
                        INSERT INTO bank_treasury (bank_id, currency, idempotency_key, request_sha256,
                            cb_facility_enabled, cb_penalty_rate, deposit_insurance_cap_minor, initial_equity_minor,
                            cash_account_id, equity_account_id, hqla_l1_account_id, hqla_l2a_account_id,
                            loans_account_id, cb_borrowing_account_id, fire_sale_loss_account_id,
                            cb_penalty_account_id, seed_deposit_account_ids)
                        VALUES (:bankId, :currency, :key, :sha, :cbEnabled, :penalty, :cap, :equity,
                            :cash, :eq, :l1, :l2a, :loans, :cbb, :fsl, :cbp, :seeds)""")
                .param("bankId", row.bankId())
                .param("currency", row.currency())
                .param("key", row.idempotencyKey())
                .param("sha", row.requestSha256())
                .param("cbEnabled", row.cbFacilityEnabled())
                .param("penalty", row.cbPenaltyRate())
                .param("cap", row.depositInsuranceCapMinor())
                .param("equity", row.initialEquityMinor())
                .param("cash", row.cashAccountId())
                .param("eq", row.equityAccountId())
                .param("l1", row.hqlaL1AccountId())
                .param("l2a", row.hqlaL2aAccountId())
                .param("loans", row.loansAccountId())
                .param("cbb", row.cbBorrowingAccountId())
                .param("fsl", row.fireSaleLossAccountId())
                .param("cbp", row.cbPenaltyAccountId())
                .param("seeds", seeds)
                .update();
    }

    public Optional<BankTreasuryRow> findByBankId(long bankId) {
        return jdbc.sql("SELECT * FROM bank_treasury WHERE bank_id = :id")
                .param("id", bankId)
                .query(MAPPER)
                .optional();
    }

    public Optional<BankTreasuryRow> findByKey(String idempotencyKey) {
        return jdbc.sql("SELECT * FROM bank_treasury WHERE idempotency_key = :key")
                .param("key", idempotencyKey)
                .query(MAPPER)
                .optional();
    }

    /** Locks the profile row (FOR UPDATE) and returns it; empty when the bank is unmanaged. */
    public Optional<BankTreasuryRow> lockSet(long bankId) {
        return jdbc.sql("SELECT * FROM bank_treasury WHERE bank_id = :id FOR UPDATE")
                .param("id", bankId)
                .query(MAPPER)
                .optional();
    }

    /**
     * OPERATING to FAILED. Conditional on the current status; must hit exactly one row, otherwise the bank was
     * already failed (or unmanaged) and an IllegalStateException is thrown. Returns the DB failure timestamp.
     */
    public Instant markFailed(long bankId, FailureReason reason, String failedByKey) {
        Instant failedAt = jdbc.sql("""
                        UPDATE bank_treasury
                        SET status = 'FAILED', failure_reason = :reason, failed_at = now(), failed_by_key = :key
                        WHERE bank_id = :id AND status = 'OPERATING'
                        RETURNING failed_at""")
                .param("id", bankId)
                .param("reason", reason.name())
                .param("key", failedByKey)
                .query((rs, n) -> rs.getTimestamp("failed_at").toInstant())
                .optional()
                .orElseThrow(() -> new IllegalStateException("bank " + bankId + " is not OPERATING"));
        return failedAt;
    }

    public void setCbEnabled(long bankId, boolean enabled) {
        int updated = jdbc.sql("UPDATE bank_treasury SET cb_facility_enabled = :e WHERE bank_id = :id")
                .param("e", enabled)
                .param("id", bankId)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("no treasury profile for bank " + bankId);
        }
    }

    public void setWithdrawalGate(long bankId, boolean closed) {
        int updated = jdbc.sql("UPDATE bank_treasury SET withdrawal_gate_closed = :c WHERE bank_id = :id")
                .param("c", closed)
                .param("id", bankId)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("no treasury profile for bank " + bankId);
        }
    }

    private static BankTreasuryRow map(java.sql.ResultSet rs, int n) throws SQLException {
        String reason = rs.getString("failure_reason");
        java.sql.Timestamp failedAt = rs.getTimestamp("failed_at");
        return new BankTreasuryRow(
                rs.getLong("bank_id"),
                rs.getString("currency"),
                rs.getString("idempotency_key"),
                rs.getString("request_sha256"),
                BankStatus.valueOf(rs.getString("status")),
                reason == null ? null : FailureReason.valueOf(reason),
                failedAt == null ? null : failedAt.toInstant(),
                rs.getString("failed_by_key"),
                rs.getBoolean("cb_facility_enabled"),
                rs.getBigDecimal("cb_penalty_rate"),
                rs.getLong("deposit_insurance_cap_minor"),
                rs.getLong("initial_equity_minor"),
                rs.getLong("cash_account_id"),
                rs.getLong("equity_account_id"),
                rs.getLong("hqla_l1_account_id"),
                rs.getLong("hqla_l2a_account_id"),
                rs.getLong("loans_account_id"),
                rs.getLong("cb_borrowing_account_id"),
                rs.getLong("fire_sale_loss_account_id"),
                rs.getLong("cb_penalty_account_id"),
                ids(rs.getArray("seed_deposit_account_ids")),
                rs.getBoolean("withdrawal_gate_closed"));
    }

    private static List<Long> ids(Array array) throws SQLException {
        Object[] values = (Object[]) array.getArray();
        List<Long> out = new ArrayList<>(values.length);
        for (Object v : values) {
            out.add(((Number) v).longValue());
        }
        return List.copyOf(out);
    }
}
