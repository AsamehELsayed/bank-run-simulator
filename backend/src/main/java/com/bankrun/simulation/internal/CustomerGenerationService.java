package com.bankrun.simulation.internal;

import com.bankrun.ledger.BatchLedgerService;
import com.bankrun.ledger.DuplicateIdempotencyKeyException;
import com.bankrun.ledger.IdempotencyKeyReusedException;
import com.bankrun.ledger.InvalidIdempotencyKeyException;
import com.bankrun.ledger.OpenDepositAccountsCommand;
import com.bankrun.ledger.OpenedDepositAccounts;
import com.bankrun.simulation.GenerationBankFailedException;
import com.bankrun.simulation.InvalidScenarioException;
import com.bankrun.simulation.internal.engine.CustomerGenerator;
import com.bankrun.simulation.internal.engine.GeneratedCustomers;
import com.bankrun.simulation.internal.engine.Segment;
import com.bankrun.simulation.internal.persistence.CustomerGenerationRepository;
import com.bankrun.treasury.BankStatus;
import com.bankrun.treasury.TreasuryService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.SplittableRandom;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Idempotent {@code customers:generate} on an existing treasury-managed bank (M3 plan D14). */
@Service
public class CustomerGenerationService {

    private static final int MAX_COUNT = 100_000;

    public record Generated(CustomerGenerationRepository.Row row, boolean replayed) {}

    private final CustomerGenerationRepository generations;
    private final BatchLedgerService ledger;
    private final TreasuryService treasury;
    private final TransactionTemplate tx;

    CustomerGenerationService(CustomerGenerationRepository generations, BatchLedgerService ledger,
                              TreasuryService treasury, PlatformTransactionManager transactionManager) {
        this.generations = generations;
        this.ledger = ledger;
        this.treasury = treasury;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Generated generate(long bankId, String key, Integer count, Long seed) {
        if (key.isEmpty() || key.length() > 255 || !key.chars().allMatch(c -> c >= 0x21 && c <= 0x7E)) {
            throw new InvalidIdempotencyKeyException("must be 1..255 printable ASCII characters");
        }
        if (count == null || count < 1 || count > MAX_COUNT) {
            throw new InvalidScenarioException("count", "must be 1.." + MAX_COUNT);
        }
        if (seed == null) {
            throw new InvalidScenarioException("seed", "is required");
        }
        String requestSha = sha256(bankId + "|" + count + "|" + seed + "|DEFAULT");

        Optional<CustomerGenerationRepository.Row> existing = generations.findByKey(key);
        if (existing.isPresent()) {
            return replay(existing.get(), key, requestSha);
        }
        try {
            return tx.execute(s -> create(bankId, key, requestSha, count, seed));
        } catch (DuplicateKeyException | DuplicateIdempotencyKeyException e) {
            CustomerGenerationRepository.Row winner = generations.findByKey(key)
                    .orElseThrow(() -> new IdempotencyKeyReusedException(key));
            return replay(winner, key, requestSha);
        }
    }

    private Generated create(long bankId, String key, String requestSha, int count, long seed) {
        requireOperating(bankId);
        GeneratedCustomers customers = CustomerGenerator.generate(new SplittableRandom(seed).split(), count);
        OpenedDepositAccounts opened = ledger.openFundedDepositAccounts(new OpenDepositAccountsCommand(bankId,
                customers.opening(), "gen:" + key + ":", "generate", null, null));
        // checked again now that the reserve is locked: a bank cannot fail between here and the commit
        requireOperating(bankId);

        long[] accountIds = opened.accountIds();
        Long[] ids = new Long[count];
        String[] segments = new String[count];
        Long[] opening = new Long[count];
        Integer[] degrees = new Integer[count];
        int[] bySegment = new int[Segment.values().length];
        for (int i = 0; i < count; i++) {
            Segment segment = Segment.fromCode(customers.segment()[i]);
            bySegment[segment.ordinal()]++;
            ids[i] = accountIds[i];
            segments[i] = segment.name();
            opening[i] = customers.opening()[i];
            degrees[i] = customers.degree()[i];
        }
        long id = generations.insert(bankId, key, requestSha, seed, count, opened.totalMinor(),
                opened.currency().getCurrencyCode(), bySegment[Segment.RETAIL.ordinal()],
                bySegment[Segment.SME.ordinal()], bySegment[Segment.CORPORATE.ordinal()]);
        generations.insertCustomers(bankId, id, ids, segments, opening, degrees);
        return new Generated(generations.findByKey(key).orElseThrow(), false);
    }

    private void requireOperating(long bankId) {
        if (treasury.status(bankId) == BankStatus.FAILED) {
            throw new GenerationBankFailedException(bankId);
        }
    }

    private static Generated replay(CustomerGenerationRepository.Row row, String key, String requestSha) {
        if (!row.requestSha256().equals(requestSha)) {
            throw new IdempotencyKeyReusedException(key);
        }
        return new Generated(row, true);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
