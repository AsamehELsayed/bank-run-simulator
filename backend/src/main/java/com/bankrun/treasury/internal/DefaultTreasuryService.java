package com.bankrun.treasury.internal;

import com.bankrun.common.Money;
import com.bankrun.ledger.AccountService;
import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.BalanceSheet;
import com.bankrun.ledger.BankAccounts;
import com.bankrun.ledger.BankPosition;
import com.bankrun.ledger.BatchLedgerService;
import com.bankrun.ledger.DepositExposure;
import com.bankrun.ledger.DuplicateIdempotencyKeyException;
import com.bankrun.ledger.EntryKind;
import com.bankrun.ledger.IdempotencyKeyReusedException;
import com.bankrun.ledger.InvalidIdempotencyKeyException;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.NewEntry;
import com.bankrun.ledger.NewPosting;
import com.bankrun.ledger.OpenDepositAccountsCommand;
import com.bankrun.ledger.OpenedDepositAccounts;
import com.bankrun.treasury.BankAccountIds;
import com.bankrun.treasury.BankNotFoundException;
import com.bankrun.treasury.BankStatus;
import com.bankrun.treasury.BulkBankCommand;
import com.bankrun.treasury.CreateBankCommand;
import com.bankrun.treasury.CreatedBank;
import com.bankrun.treasury.CreatedBulkBank;
import com.bankrun.treasury.InvalidBalanceSheetException;
import com.bankrun.treasury.LiquidityReport;
import com.bankrun.treasury.TreasuryService;
import com.bankrun.treasury.internal.persistence.BankTreasuryRepository;
import com.bankrun.treasury.internal.persistence.BankTreasuryRow;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Bank creation, liquidity report and the CB lever. {@link #createBank} is deliberately NOT {@code @Transactional}:
 * a same-key race aborts the loser's PostgreSQL transaction, so the replay lookup must run in a fresh one (M1 D7 shape).
 */
@Service
class DefaultTreasuryService implements TreasuryService {

    private static final String SYSTEM = "system";
    private static final int MAX_KEY_LENGTH = 255;
    /** Journal and treasury keys of the economic run; HTTP clients may not use it for a bank. */
    private static final String SIM_KEY_PREFIX = "sim:";
    private static final int MAX_BULK_DEPOSITS = 1_000_000;

    private final AccountService accounts;
    private final LedgerService ledger;
    private final BatchLedgerService batchLedger;
    private final BankTreasuryRepository treasury;
    private final AssetClassCatalog catalog;
    private final TransactionTemplate tx;

    DefaultTreasuryService(AccountService accounts, LedgerService ledger, BatchLedgerService batchLedger,
                           BankTreasuryRepository treasury, AssetClassCatalog catalog,
                           PlatformTransactionManager transactionManager) {
        this.accounts = accounts;
        this.ledger = ledger;
        this.batchLedger = batchLedger;
        this.treasury = treasury;
        this.catalog = catalog;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    // ------------------------------------------------------------------ createBank

    @Override
    public CreatedBank createBank(CreateBankCommand c) {
        Validated v = validate(c);
        String key = c.idempotencyKey();
        String sha = CreateBankFingerprint.of(c, v.penalty());

        Optional<BankTreasuryRow> existing = treasury.findByKey(key);
        if (existing.isPresent()) {
            return replayOrReject(existing.get(), c, sha);
        }
        try {
            return tx.execute(status -> create(c, v, sha));
        } catch (DuplicateKeyException | DuplicateIdempotencyKeyException e) {
            // the failed transaction has rolled back; read the winner in a fresh one
            Optional<BankTreasuryRow> winner = tx.execute(status -> treasury.findByKey(key));
            if (winner == null || winner.isEmpty()) {
                // the key is held by a ledger entry that is not a bank creation
                throw new IdempotencyKeyReusedException(key);
            }
            return replayOrReject(winner.get(), c, sha);
        }
    }

    private record Validated(BigDecimal penalty, long equity, long assetsTotal) {}

    private static Validated validate(CreateBankCommand c) {
        if (c == null) {
            throw new IllegalArgumentException("command is required");
        }
        validateKey(c.idempotencyKey());
        if (c.idempotencyKey().startsWith(SIM_KEY_PREFIX)) {
            throw new InvalidIdempotencyKeyException("the " + SIM_KEY_PREFIX + " prefix is reserved");
        }
        validateSheet(c.name(), c.currency(), c.cashMinor(), c.hqlaL1Minor(), c.hqlaL2aMinor(), c.loansMinor(),
                c.depositInsuranceCapMinor());
        List<Long> deposits = c.depositsMinor();
        if (deposits == null || deposits.size() > TreasuryParameters.MAX_SEED_DEPOSITS) {
            throw new IllegalArgumentException(
                    "deposits are required and limited to " + TreasuryParameters.MAX_SEED_DEPOSITS);
        }
        BigDecimal penalty = penaltyOf(c.cbPenaltyRate());
        try {
            long sumDeposits = 0L;
            for (Long d : deposits) {
                if (d == null || d <= 0) {
                    throw new IllegalArgumentException("every deposit must be positive");
                }
                sumDeposits = Math.addExact(sumDeposits, d);
            }
            return derive(penalty, c.cashMinor(), c.hqlaL1Minor(), c.hqlaL2aMinor(), c.loansMinor(), sumDeposits);
        } catch (ArithmeticException e) {
            throw new InvalidBalanceSheetException("balance sheet amounts overflow");
        }
    }

    private static void validateKey(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            throw new InvalidIdempotencyKeyException("must be 1.." + MAX_KEY_LENGTH + " characters");
        }
        for (int i = 0; i < key.length(); i++) {
            char ch = key.charAt(i);
            if (ch < 0x21 || ch > 0x7E) {
                throw new InvalidIdempotencyKeyException("must be printable ASCII (0x21-0x7E)");
            }
        }
    }

    private static void validateSheet(String name, Currency currency, long cash, long l1, long l2a, long loans,
                                      long cap) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        if (currency == null) {
            throw new IllegalArgumentException("currency is required");
        }
        if (cash < 0 || l1 < 0 || l2a < 0 || loans < 0 || cap < 0) {
            throw new IllegalArgumentException("amounts must not be negative");
        }
    }

    private static BigDecimal penaltyOf(BigDecimal requested) {
        try {
            return RoundingPolicy.rate(requested == null
                    ? TreasuryParameters.DEFAULT_CB_PENALTY
                    : requested.toPlainString());
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new IllegalArgumentException("invalid cbPenaltyRate: " + requested);
        }
    }

    /** Equity must be positive. Overflow raises ArithmeticException, which the callers translate. */
    private static Validated derive(BigDecimal penalty, long cash, long l1, long l2a, long loans, long sumDeposits) {
        long assets = Math.addExact(Math.addExact(cash, l1), Math.addExact(l2a, loans));
        long equity = Math.subtractExact(assets, sumDeposits);
        if (equity <= 0) {
            throw new InvalidBalanceSheetException(
                    "derived equity must be positive but is " + equity + " (assets " + assets + ", deposits "
                            + sumDeposits + ")");
        }
        return new Validated(penalty, equity, Math.subtractExact(assets, cash));
    }

    private CreatedBank create(CreateBankCommand c, Validated v, String sha) {
        Currency currency = c.currency();
        String key = c.idempotencyKey();
        OpenedBank bank = openAccounts(c.name(), new Money(v.equity(), currency), key);
        long bankId = bank.bankId();

        List<Long> depositAccounts = new ArrayList<>(c.depositsMinor().size());
        for (int i = 0; i < c.depositsMinor().size(); i++) {
            long acct = accounts.openCustomerDepositAccount(bankId, null);
            // posted directly, not via AccountService.deposit: its "deposit:" namespace belongs to client keys.
            // "seed:" + createBankKey + ":" + i is unique per (key, i) (i has no colon) and never client-reachable
            Money seed = new Money(c.depositsMinor().get(i), currency);
            ledger.post(NewEntry.of(bankId, EntryKind.DEPOSIT, "seed:" + key + ":" + i, SYSTEM,
                    new NewPosting(bank.ids().cashReserve(), seed), new NewPosting(acct, seed.negate())));
            depositAccounts.add(acct);
        }

        purchaseAssets(bank, currency, v, c.hqlaL1Minor(), c.hqlaL2aMinor(), c.loansMinor(), null, null);

        BankTreasuryRow row = profile(bank, currency, key, sha, c.centralBankFacilityEnabled(),
                c.depositInsuranceCapMinor(), v, List.copyOf(depositAccounts));
        treasury.insert(row);
        return toCreated(row, c.name(), false);
    }

    // ------------------------------------------------------------------ createBulkBank

    @Override
    @Transactional
    public CreatedBulkBank createBulkBank(BulkBankCommand c) {
        Validated v = validateBulk(c);
        Currency currency = c.currency();
        String key = c.idempotencyKey();

        OpenedBank bank = openAccounts(c.name(), new Money(v.equity(), currency), key);
        Long simTime = c.simRunId() == null ? null : 0L; // setup happens at virtual time 0
        OpenedDepositAccounts deposits = batchLedger.openFundedDepositAccounts(new OpenDepositAccountsCommand(
                bank.bankId(), c.depositsMinor(), c.depositKeyPrefix(), SYSTEM, c.simRunId(), simTime));
        purchaseAssets(bank, currency, v, c.hqlaL1Minor(), c.hqlaL2aMinor(), c.loansMinor(), c.simRunId(), simTime);

        // no seed ids: an array of 1M ids would be de-TOASTed on every read of the row
        BankTreasuryRow row = profile(bank, currency, key, bulkFingerprint(c, v.penalty()),
                c.centralBankFacilityEnabled(), c.depositInsuranceCapMinor(), v, List.of());
        try {
            treasury.insert(row);
        } catch (DuplicateKeyException e) {
            throw new DuplicateIdempotencyKeyException(key);
        }
        return new CreatedBulkBank(bank.bankId(), row.currency(), v.equity(), bank.ids(), deposits.accountIds());
    }

    private static Validated validateBulk(BulkBankCommand c) {
        if (c == null) {
            throw new IllegalArgumentException("command is required");
        }
        validateKey(c.idempotencyKey());
        if (!c.idempotencyKey().startsWith(SIM_KEY_PREFIX)) {
            throw new InvalidIdempotencyKeyException("must start with " + SIM_KEY_PREFIX);
        }
        if (c.depositKeyPrefix() == null || !c.depositKeyPrefix().startsWith(SIM_KEY_PREFIX)) {
            throw new InvalidIdempotencyKeyException("deposit key prefix must start with " + SIM_KEY_PREFIX);
        }
        validateSheet(c.name(), c.currency(), c.cashMinor(), c.hqlaL1Minor(), c.hqlaL2aMinor(), c.loansMinor(),
                c.depositInsuranceCapMinor());
        long[] deposits = c.depositsMinor();
        if (deposits == null || deposits.length < 1 || deposits.length > MAX_BULK_DEPOSITS) {
            throw new IllegalArgumentException("deposits must hold 1.." + MAX_BULK_DEPOSITS + " amounts");
        }
        BigDecimal penalty = penaltyOf(c.cbPenaltyRate());
        try {
            long sumDeposits = 0L;
            for (long d : deposits) {
                if (d <= 0) {
                    throw new IllegalArgumentException("every deposit must be positive");
                }
                sumDeposits = Math.addExact(sumDeposits, d);
            }
            return derive(penalty, c.cashMinor(), c.hqlaL1Minor(), c.hqlaL2aMinor(), c.loansMinor(), sumDeposits);
        } catch (ArithmeticException e) {
            throw new InvalidBalanceSheetException("balance sheet amounts overflow");
        }
    }

    /** request_sha256 of a bulk bank. Nothing replays on it; it records what the bank was created from. */
    private static String bulkFingerprint(BulkBankCommand c, BigDecimal penalty) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((c.name().length() + ":" + c.name() + "|" + c.currency().getCurrencyCode() + "|"
                    + c.cashMinor() + "|" + c.hqlaL1Minor() + "|" + c.hqlaL2aMinor() + "|" + c.loansMinor() + "|"
                    + c.depositInsuranceCapMinor() + "|" + c.centralBankFacilityEnabled() + "|"
                    + penalty.toPlainString() + "|").getBytes(StandardCharsets.UTF_8));
            for (long d : c.depositsMinor()) {
                digest.update((d + ",").getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ shared creation steps

    private record OpenedBank(long bankId, BankAccountIds ids) {}

    /** Bank, reserve, equity (with the CAPITAL entry) and the six treasury accounts. */
    private OpenedBank openAccounts(String name, Money equity, String key) {
        BankAccounts bank = accounts.openBank(name, equity, key);
        long bankId = bank.bankId();
        long l1 = accounts.openBankAccount(bankId, AccountType.HQLA_L1);
        long l2a = accounts.openBankAccount(bankId, AccountType.HQLA_L2A);
        long loans = accounts.openBankAccount(bankId, AccountType.LOANS);
        long cbBorrowing = accounts.openBankAccount(bankId, AccountType.CB_BORROWING);
        long fireSaleLoss = accounts.openBankAccount(bankId, AccountType.FIRE_SALE_LOSS);
        long cbPenalty = accounts.openBankAccount(bankId, AccountType.CB_PENALTY_EXPENSE);
        return new OpenedBank(bankId, new BankAccountIds(bank.cashReserveAccountId(), bank.equityAccountId(), l1, l2a,
                loans, cbBorrowing, fireSaleLoss, cbPenalty));
    }

    private void purchaseAssets(OpenedBank bank, Currency currency, Validated v, long l1, long l2a, long loans,
                                Long simRunId, Long simTime) {
        if (v.assetsTotal() <= 0) {
            return;
        }
        List<NewPosting> postings = new ArrayList<>();
        addIfPositive(postings, bank.ids().hqlaL1(), l1, currency);
        addIfPositive(postings, bank.ids().hqlaL2a(), l2a, currency);
        addIfPositive(postings, bank.ids().loans(), loans, currency);
        postings.add(new NewPosting(bank.ids().cashReserve(), new Money(v.assetsTotal(), currency).negate()));
        ledger.post(new NewEntry(bank.bankId(), EntryKind.ASSET_PURCHASE,
                "bank-" + bank.bankId() + ":asset-purchase", SYSTEM, postings, simRunId, simTime));
    }

    private static BankTreasuryRow profile(OpenedBank bank, Currency currency, String key, String sha,
                                           boolean cbEnabled, long insuranceCap, Validated v, List<Long> seeds) {
        BankAccountIds a = bank.ids();
        return new BankTreasuryRow(bank.bankId(), currency.getCurrencyCode(), key, sha, BankStatus.OPERATING, null,
                null, null, cbEnabled, v.penalty(), insuranceCap, v.equity(), a.cashReserve(), a.equity(), a.hqlaL1(),
                a.hqlaL2a(), a.loans(), a.cbBorrowing(), a.fireSaleLoss(), a.cbPenaltyExpense(), seeds);
    }

    private static void addIfPositive(List<NewPosting> postings, long account, long minor, Currency currency) {
        if (minor > 0) {
            postings.add(new NewPosting(account, new Money(minor, currency)));
        }
    }

    private static CreatedBank replayOrReject(BankTreasuryRow row, CreateBankCommand c, String sha) {
        if (!row.requestSha256().equals(sha)) {
            throw new IdempotencyKeyReusedException(c.idempotencyKey());
        }
        // same fingerprint means the same payload, so the command's name is the stored name
        return toCreated(row, c.name(), true);
    }

    private static CreatedBank toCreated(BankTreasuryRow r, String name, boolean replayed) {
        return new CreatedBank(r.bankId(), name, r.currency(), r.initialEquityMinor(),
                new BankAccountIds(r.cashAccountId(), r.equityAccountId(), r.hqlaL1AccountId(), r.hqlaL2aAccountId(),
                        r.loansAccountId(), r.cbBorrowingAccountId(), r.fireSaleLossAccountId(),
                        r.cbPenaltyAccountId()),
                r.seedDepositAccountIds(), replayed);
    }

    // ------------------------------------------------------------------ liquidity

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LiquidityReport liquidity(long bankId) {
        BankTreasuryRow row = treasury.findByBankId(bankId).orElseThrow(() -> new BankNotFoundException(bankId));
        Currency currency = Currency.getInstance(row.currency());
        BankPosition position = ledger.position(bankId, new Money(row.depositInsuranceCapMinor(), currency));
        BalanceSheet sheet = position.sheet();
        DepositExposure exposure = position.exposure();

        long cash = sheet.total(AccountType.CASH_RESERVE).amountMinor();
        long l1 = sheet.total(AccountType.HQLA_L1).amountMinor();
        long l2a = sheet.total(AccountType.HQLA_L2A).amountMinor();
        long loans = sheet.total(AccountType.LOANS).amountMinor();
        long cbOut = sheet.total(AccountType.CB_BORROWING).amountMinor();
        long insured = exposure.insured().amountMinor();
        long uninsured = exposure.uninsured().amountMinor();
        boolean failed = row.status() == BankStatus.FAILED;

        LiquidityFigures f = LiquidityCalculator.compute(new LiquidityInput(cash, l1, l2a, loans, cbOut, insured,
                uninsured, row.cbFacilityEnabled(), row.cbPenaltyRate(), failed, catalog.get("CASH"),
                catalog.get("HQLA_L1"), catalog.get("HQLA_L2A"), catalog.get("LOANS")));

        return new LiquidityReport(bankId, row.currency(), row.status(), row.failureReason(), row.failedAt(), cash, l1,
                l2a, loans, sheet.assets().amountMinor(), sheet.total(AccountType.CUSTOMER_DEPOSIT).amountMinor(),
                insured, uninsured, cbOut, sheet.total(AccountType.FIRE_SALE_LOSS).amountMinor(),
                sheet.equity().amountMinor(), f.hqlaAfterHaircut(), f.netOutflows30d(), f.lcr(), f.lcrCompliant(),
                f.survivalHours(), f.survivalCapped(), row.cbFacilityEnabled(), row.cbPenaltyRate(),
                row.depositInsuranceCapMinor(), sheet.balanced());
    }

    // ------------------------------------------------------------------ lever and status

    @Override
    @Transactional
    public void setCentralBankFacility(long bankId, boolean enabled) {
        // only the bank_treasury row is locked, so this cannot close a lock cycle with withdrawals (D2)
        treasury.lockSet(bankId).orElseThrow(() -> new BankNotFoundException(bankId));
        treasury.setCbEnabled(bankId, enabled);
    }

    @Override
    @Transactional
    public void setWithdrawalGate(long bankId, boolean closed) {
        // like the CB lever: only the bank_treasury row is locked
        treasury.lockSet(bankId).orElseThrow(() -> new BankNotFoundException(bankId));
        treasury.setWithdrawalGate(bankId, closed);
    }

    @Override
    @Transactional(readOnly = true)
    public BankStatus status(long bankId) {
        return treasury.findByBankId(bankId).orElseThrow(() -> new BankNotFoundException(bankId)).status();
    }
}
