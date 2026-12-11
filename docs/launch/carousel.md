# Carousel (7 slides, text draft, not published)

1. **Would your bank survive a run?**
   I simulated one.

2. **The setup**
   Synthetic customers, a double-entry ledger, a balance sheet and a virtual clock.

3. **How a bank pays**
   Cash first. Then bonds sold at a haircut. Then the central bank, if it is open.

4. **100 runs**
   4 insurance caps × 5 contagion levels × 5 seeds, 2000 customers per run.
   Image: `docs/media/heatmap.png`

5. **What changed the outcome**
   At 5% contagion per hour: caps up to 1M USD, 0 of 5 survived. Full insurance, 5 of 5.
   Caps of 0, 250k and 1M USD gave the same survival counts in this model.

6. **The hot row**
   One cash row, every withdrawal waiting on it.
   16 shards: 43 → 250 withdrawals per second at 200 users (one run each, one laptop; opt-in, not the default).

7. **Keeping money correct**
   No floats. Append-only postings. Idempotency enforced by the database.
   0 reconciliation violations over the 12 final load runs.

Footer on every slide: educational model, synthetic data, not financial advice.
