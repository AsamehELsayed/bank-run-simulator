# Bank Run Simulator — خطة المشروع والتصميم

> محاكاة لبنك رقمي بيحاول آلاف العملاء يسحبوا فلوسهم منه في نفس الوقت، وقياس قدرته على تحمّل أزمة السيولة.
> Stack: **Java 21+/Spring Boot · Angular · PostgreSQL · Docker Compose**
> الهدف: مشروع portfolio يتنزل على LinkedIn ويوري إنك فاهم **money correctness + concurrency + liquidity risk**.

---

## 0. الفكرة الأساسية في التصميم (اقرأها الأول)

المشروع فيه **حاجتين مختلفتين** لازم نفصلهم من البداية، ودي أهم نقطة في الخطة كلها:

| | **Economic run (المحاكاة الاقتصادية)** | **Technical run (اختبار الضغط الحقيقي)** |
|---|---|---|
| السؤال | البنك هيعيش كام ساعة لو 30% من الودائع خرجت؟ | الـ API بيستحمل 5,000 طلب سحب في الثانية من غير ما الفلوس تبوظ؟ |
| الوقت | **Virtual clock**: 48 ساعة محاكاة بتخلص في ثواني | وقت حقيقي |
| العملاء | 10k–1M عميل synthetic، كل واحد له سلوك | k6 / Gatling بيضربوا الـ HTTP API |
| المقياس | Survival horizon, LCR, fire-sale losses | p99 latency, throughput, صفر أخطاء في الـ ledger |

لو خلطتهم (يعني تشغّل "آلاف العملاء" كـ threads حقيقية بتنام وتصحى) المحاكاة هتاخد ساعات ونتايجها هتعتمد على سرعة اللابتوب، مش على الاقتصاد. فالقرار: **محرك واحد للـ ledger**، وفوقه وضعين للتشغيل. (شوف ADR-001 تحت.)

---

## 1. Customer journey

- **Actor:** عميل البنك الرقمي (retail أو corporate، insured أو uninsured).
- **Trigger:** صدمة (إشاعة على السوشيال، خسارة في محفظة السندات، خبر عن بنك تاني) ← العملاء يبدأوا يسحبوا ← اللي شاف غيره بيسحب يسحب هو كمان (contagion).
- **Done للعميل:** طلب السحب يتنفذ، أو يترفض بوضوح (withdrawal gate / البنك فشل)، **من غير ما يتخصم مرتين أو يضيع**.
- **Done للبنك/المستخدم بتاع الأداة:** تقرير: البنك عاش ولا وقع، امتى، وليه، وإيه الـ policy اللي كانت هتنقذه.
- **Journey type:** Payments / money movement + Treasury (liquidity management).

## 2. Layers & ownership

```mermaid
flowchart LR
  subgraph Channel
    UI[Angular dashboard<br/>scenario builder + live charts]
    LOAD[k6 / Gatling<br/>load generator]
  end
  subgraph Integration["Integration / API (Spring Boot)"]
    API[REST API<br/>idempotency, rate limit]
    SSE[SSE stream<br/>live metrics]
  end
  subgraph Core["Core (Spring Boot modules)"]
    LEDGER[(Ledger<br/>double-entry)]
    TREAS[Treasury<br/>liquidity waterfall]
    SIM[Scenario engine<br/>virtual clock]
    MET[Metrics & reports]
  end
  DB[(PostgreSQL)]
  UI --> API
  UI <-- SSE
  LOAD --> API
  API --> LEDGER
  SIM --> LEDGER
  LEDGER --> TREAS
  TREAS --> LEDGER
  SIM --> MET --> SSE
  LEDGER --- DB
  TREAS --- DB
  MET --- DB
```

| State | Owner (الوحيد اللي يكتبها) |
|---|---|
| أرصدة العملاء، القيود | **Ledger module** |
| الأصول (cash, bonds, loans) وبيعها | **Treasury module** (عن طريق قيود في الـ ledger) |
| السيناريو، الساعة الافتراضية، سلوك العملاء | **Scenario engine** |
| النتائج والمؤشرات | **Metrics module** (read-only على الباقي) |

القاعدة: الـ Angular **مفيهوش أي business rule**؛ هو بيعرض بس.

**Architecture style:** Modular monolith (Spring Modulith) — module لكل صف فوق، والـ modules بتتكلم بـ application events. مفيش microservices ولا Kafka؛ ده مشروع شخص واحد، والـ modulith بيوري نفس الفكر من غير تكلفة التشغيل. (Kafka ممكن تبقى "Roadmap" في الـ README.)

## 3. Data model

قواعد الفلوس (من `money-rules`): **مفيش `double` أبداً**. الكاش `BIGINT` minor units (قروش/سنتات)، النِسَب `NUMERIC(9,6)` / `BigDecimal`. كل مبلغ معاه `currency`. القيود append-only والأرصدة مشتقة.

```
bank            (id, name, currency CHAR(3), created_at)
account         (id, bank_id, type: CUSTOMER_DEPOSIT|CASH_RESERVE|HQLA_L1|HQLA_L2A|LOANS|CB_BORROWING|EQUITY|FIRE_SALE_LOSS,
                 customer_id NULL, currency, version BIGINT)            -- version للـ optimistic locking
account_balance (account_id PK, balance_minor BIGINT, updated_at)      -- projection تتحدث في نفس الـ transaction
journal_entry   (id, bank_id, sim_run_id NULL, kind: DEPOSIT|WITHDRAWAL|ASSET_SALE|CB_LOAN|..., 
                 idempotency_key UNIQUE, occurred_at TIMESTAMPTZ, sim_time BIGINT NULL, created_by)
posting         (id, entry_id, account_id, amount_minor BIGINT, currency)   -- مجموع postings لكل entry = 0
customer        (id, bank_id, segment: RETAIL|SME|CORPORATE, insured_cap_minor, panic_threshold NUMERIC, 
                 network_degree INT, seed BIGINT)
withdrawal_request (id, customer_id, amount_minor, status: PENDING|SETTLED|REJECTED|QUEUED,
                 reject_reason, idempotency_key UNIQUE, requested_at, settled_at)
asset_class     (code, haircut NUMERIC(9,6), liquidation_hours INT, fire_sale_discount NUMERIC(9,6))
scenario        (id, name, params JSONB, seed BIGINT)
sim_run         (id, scenario_id, status, started_at, finished_at, outcome: SURVIVED|FAILED, failed_at_sim_time)
metric_snapshot (sim_run_id, sim_time, deposits_minor, cash_minor, hqla_minor, lcr NUMERIC, 
                 outflow_rate NUMERIC, queue_len INT, panic_share NUMERIC)   -- PK (sim_run_id, sim_time)
```

**Invariants (هتبقى tests):**
1. `SUM(posting.amount_minor) = 0` لكل `journal_entry` (double-entry).
2. مجموع الأصول = مجموع الالتزامات + الـ equity في أي لحظة.
3. رصيد عميل عمره ما يبقى سالب.
4. نفس الـ `idempotency_key` = نفس النتيجة، ومفيش خصم مرتين.
5. نفس الـ `seed` + نفس السيناريو = نفس النتيجة بالظبط (reproducibility).

## 4. API (مسودة)

| Method | Path | ملاحظات |
|---|---|---|
| POST | `/api/banks` | إنشاء بنك بـ balance sheet ابتدائي |
| POST | `/api/banks/{id}/customers:generate` | توليد N عميل synthetic بـ seed |
| POST | `/api/accounts/{id}/withdrawals` | Header `Idempotency-Key` إجباري. `201` نفذ، `200` replay، `409` رصيد غير كافي، `423` withdrawal gate مقفول، `503` البنك فشل |
| GET  | `/api/banks/{id}/liquidity` | cash, HQLA بعد الـ haircut, LCR, survival horizon |
| POST | `/api/scenarios` / GET list | سيناريوهات جاهزة + custom |
| POST | `/api/scenarios/{id}/runs` | يبدأ run → `202` + `runId` |
| GET  | `/api/runs/{runId}/stream` | **SSE** بالـ metric snapshots لايف |
| GET  | `/api/runs/{runId}/report` | النتيجة النهائية |
| POST | `/api/experiments` | Monte Carlo: نفس السيناريو × N seeds × parameter sweep |

Errors بصيغة RFC 9457 `ProblemDetail` (موجودة built-in في Spring).

## 5. Flow

### Withdrawal (happy path)
1. API يستقبل الطلب ويتأكد من `Idempotency-Key` (لو موجود ← يرجّع النتيجة القديمة).
2. `@Transactional`: `SELECT … FOR UPDATE` على حساب العميل **وحساب الـ cash reserve** (بترتيب ثابت بالـ id عشان نمنع deadlock).
3. يتأكد من الرصيد ← يكتب `journal_entry` + postings (‑ودايع العميل، ‑cash) ← يحدّث الـ projection.
4. Commit ← event `WithdrawalSettled` ← metrics.

### Liquidity waterfall (لما الكاش يخلص)
1. Cash reserve
2. بيع **HQLA L1** (سندات حكومية، haircut ≈ 0%)
3. بيع **HQLA L2A** (haircut 15%)
4. **Central bank facility** (اقتراض بضمان أصول، بفايدة penalty) — lever ممكن تقفله
5. **Fire sale** للقروض بخصم كبير ← خسارة تاكل الـ equity
6. لو equity ≤ 0 أو مفيش سيولة ← **البنك فشل** ← كل الطلبات `503`

### Failure paths
- طلبين بنفس الـ key في نفس الوقت ← unique constraint في الـ DB تمنع التاني، والتاني يقرأ نتيجة الأول.
- Deadlock / lock timeout ← retry محدود (3 مرات) مع backoff، بعدها `503`.
- الـ run اتقفل في النص (restart) ← الـ run يتعلم `ABORTED`، والـ ledger سليم لأن كل خطوة transaction.
- Hot row: حساب الـ cash reserve كل السحوبات بتقفل عليه ← ده **bottleneck متعمد** هنقيسه في M5 ونحله (sharded reserve sub-accounts) ونوري الفرق بالأرقام. ده أقوى جزء في البوست.

### نموذج سلوك العملاء (Scenario engine)
لكل tick افتراضي (مثلاً 5 دقايق):
```
p_withdraw(i,t) = base_rate
                + shock(t)                         -- الإشاعة/الخبر
                + contagion * observed_outflow_share(t) * network_degree_i
                + uninsured_penalty * (balance_i > insured_cap)
```
لو العميل اتخض بيسحب جزء أو كل رصيده. ده مستوحى من Diamond–Dybvig + نماذج الـ contagion، ومش محتاج يبقى دقيق أكاديمياً — المهم يبقى **parameterized وreproducible** ومعاير على أرقام حقيقية:
- SVB خسرت ~25% من الودائع في يوم واحد (9 مارس 2023) ← سيناريو "SVB-like".
- BIS: القنوات الرقمية + السوشيال ممكن تضغط الـ run من أيام لساعات ← سيناريو "Digital run".
- LCR (Basel III): HQLA ÷ صافي التدفقات الخارجة في 30 يوم ≥ 100%.

**Policy levers** المستخدم يقدر يلعب بيها: withdrawal limit/يوم، withdrawal gate، deposit insurance cap، central bank facility on/off، رفع سعر الفايدة على الودائع.

## 6. Technology enablers (اللي ليه لازمة بس)

| Tech | ليه هنا |
|---|---|
| Java 21+ **virtual threads** | آلاف الطلبات المتزامنة من غير thread pool ضخم |
| Spring Modulith | حدود واضحة بين الـ modules + test لكل module |
| PostgreSQL + Flyway | row locks حقيقية، unique constraints، migrations |
| Testcontainers | tests الـ concurrency لازم تبقى على Postgres حقيقي، مش H2 |
| SSE | لايف من السيرفر للـ dashboard (أبسط من WebSocket لاتجاه واحد) |
| Micrometer + Prometheus + Grafana | p99 latency و lock wait في M5 |
| k6 أو Gatling | اختبار الضغط الحقيقي |
| Angular (standalone + signals) + charts (ngx-echarts) | الـ dashboard |
| GitHub Actions | CI: build + tests على كل push (ده بيبان في البروفايل) |

## 7. Risks & controls

- **Correctness:** الـ invariants فوق كـ property-based tests (jqwik) + concurrency test بـ 1000 thread.
- **Determinism:** كل random من `SplittableRandom(seed)`؛ ممنوع `Math.random()`.
- **Security:** حتى لو demo، API key بسيط للـ endpoints اللي بتكتب + rate limit (Bucket4j). مفيش PII حقيقي — كل العملاء synthetic.
- **Disclaimer:** الـ README يقول بوضوح إنها أداة تعليمية مش نموذج regulatory ولا نصيحة مالية.
- **Operational:** reconciliation endpoint: مجموع postings = مجموع الـ projections.

## 8. KPIs

- **Customer:** % طلبات السحب اللي اتنفذت قبل فشل البنك.
- **Business/Risk:** survival horizon (ساعات)، min LCR، fire-sale losses % من الـ equity.
- **Engineering:** p99 withdrawal latency تحت الضغط، throughput (req/s)، **صفر** invariant violations.
- **Simulation:** وقت تشغيل 1M عميل × 48 ساعة افتراضية.

## 9. ADR-001: Virtual-clock simulation فوق نفس الـ ledger

- Status: proposed · Date: 2026-12-09
- **Context:** عايزين نحاكي آلاف/ملايين العملاء على مدى ساعات/أيام، وفي نفس الوقت نثبت إن الـ ledger صح تحت تزامن حقيقي.
- **Decision:** Scenario engine بـ discrete-event virtual clock، بيكتب في نفس الـ ledger service (batch per tick). اختبار التزامن الحقيقي منفصل (M5) عن طريق HTTP load.
- **Options:**

| Option | Pros | Cons |
|---|---|---|
| Thread لكل عميل في وقت حقيقي | "شكلها" واقعي | بطيئة، مش reproducible، النتيجة بتعتمد على الجهاز |
| **Virtual clock + ledger مشترك** ✅ | سريعة، reproducible، نفس قواعد الفلوس | محتاجة load test منفصل للتزامن |
| Simulation in-memory بس | أسرع حاجة | مبتثبتش أي حاجة عن الـ banking backend |

- **Consequences:** محتاجين batch posting سريع (JDBC batch)، ومحتاجين M5 منفصل للتزامن.

## 10. Interview angle
"الـ trade-off الأساسي: الـ cash reserve account بقى hot row تحت الضغط. pessimistic locking بيضمن الصحة بس بيقتل الـ throughput؛ حلّيته بـ sharded reserve sub-accounts وقست الفرق: من X لـ Y req/s من غير ولا invariant violation."

---

# Milestones

كل milestone لها: هدف، deliverables، Definition of Done (DoD)، تقسيم المهام حسب الصعوبة → الموديل، وإيه اللي هتتعلمه.
**قاعدة التفويض:** `[H]` = Haiku (سهلة/boilerplate) · `[S]` = Sonnet (متوسطة) · `[S+]` = Sonnet + مراجعة ledger-guard إجبارية (فلوس/تزامن). المراجعة دايماً Sonnet. الـ plan التفصيلي لكل milestone بيتكتب بـ Opus (effort: medium).

| # | Milestone | الحالة |
|---|---|---|
| M0 | Foundation | ✅ done |
| M1 | Core ledger + withdrawals (concurrency-safe) | ✅ done |
| M2 | Bank balance sheet + Treasury / liquidity waterfall | ✅ done |
| M3 | Scenario engine (virtual clock + customer behaviour) | ✅ (هدف 30 ثانية لـ 100k لسه مش متحقق) |
| M4 | Angular live dashboard | ✅ done |
| M5 | Real load test + hot-row optimisation + observability | ✅ done |
| M6 | Experiments, polish, README, LinkedIn launch | ✅ (البوست لسه ما اتنشرش، ومفيش deploy) |

> الحالة الرسمية متسجلة في `docs/milestones/STATUS.md` (الـ skill بيقرأ منها).

### M0 — Foundation
- **Deliverables:** git repo، `backend/` (Spring Boot, Maven, Java 21+, modules فاضية)، `frontend/` (Angular standalone)، `docker-compose.yml` (Postgres)، Flyway V1 فاضي، GitHub Actions CI، `CLAUDE.md` للمشروع، `.editorconfig`.
- **DoD:** `docker compose up -d` + `./mvnw verify` + `npm run build` كلهم أخضر محلياً وفي CI؛ health endpoint بيرد.
- **Tasks:** scaffold backend `[H]` · scaffold frontend `[H]` · compose + CI `[H]` · Spring Modulith module skeleton + ArchUnit/Modulith verification test `[S]` · CLAUDE.md بقواعد الفلوس `[S]`.
- **هتتعلم:** هيكلة monorepo، Spring Boot auto-config، Flyway، ليه Testcontainers مش H2، CI basics.

### M1 — Core ledger + withdrawals
- **Deliverables:** جداول account/journal_entry/posting/account_balance/withdrawal_request، `LedgerService.post(...)`، `POST /withdrawals` بـ idempotency، ProblemDetail errors.
- **DoD:** الـ invariants 1–4 tests خضرا؛ test بـ 1000 سحب متزامن على نفس الحساب: الرصيد النهائي مظبوط بالقرش، ومفيش سالب، ومفيش خصم مكرر؛ ledger-guard review نضيف.
- **Tasks:** Money value object (`long minor + Currency`) `[S+]` · migrations + entities `[S]` · LedgerService مع locking مرتب `[S+]` · idempotency (unique + replay) `[S+]` · controller + DTOs + ProblemDetail `[H]` · concurrency & property tests (jqwik) `[S+]`.
- **هتتعلم:** double-entry accounting، pessimistic vs optimistic locking، isolation levels، deadlocks وترتيب الأقفال، idempotency keys.

### M2 — Balance sheet + Treasury
- **Deliverables:** asset classes بالـ haircuts، إنشاء بنك بـ balance sheet ابتدائي، liquidity waterfall، حساب LCR وsurvival horizon، central bank facility، fire sale ← equity loss ← bank failure.
- **DoD:** invariant 2 (assets = liabilities + equity) بعد أي سلسلة عمليات؛ unit tests لكل خطوة في الـ waterfall بأرقام محسوبة يدوي؛ `GET /liquidity` صح.
- **Tasks:** asset model + seed data `[S]` · waterfall `[S+]` · LCR/survival calc بـ BigDecimal وrounding policy مكتوبة `[S+]` · failure state machine `[S]` · endpoints `[H]`.
- **هتتعلم:** HQLA، haircuts، LCR (Basel III)، fire-sale spiral، ليه SVB وقعت (خسائر السندات + uninsured deposits).

### M3 — Scenario engine
- **Deliverables:** customer generator (seeded)، behaviour model، virtual clock، 4 سيناريوهات جاهزة (Calm, Rumor, SVB-like, Digital-speed run)، policy levers، metric snapshots، SSE stream.
- **DoD:** نفس seed ⇒ نفس النتيجة bit-for-bit؛ 100k عميل × 48 ساعة < 30 ثانية على اللابتوب؛ سيناريو SVB-like بيطلع ~25% outflow في اليوم الأول (calibration test).
- **Tasks:** generator `[S]` · behaviour model `[S]` · discrete-event loop + batch posting `[S+]` · scenarios JSON `[H]` · SSE endpoint `[S]` · calibration tests `[S]`.
- **هتتعلم:** discrete-event simulation، Diamond–Dybvig، contagion، reproducible randomness، JDBC batching.

### M4 — Angular dashboard
- **Deliverables:** Scenario builder (sliders للـ levers)، Live run page (charts: deposits, cash/HQLA, LCR, panic share, queue) بالـ SSE، Report page، Bank balance-sheet view.
- **DoD:** run كامل من الـ UI لايف؛ responsive؛ `ng test` أخضر؛ مفيش أي حساب فلوس في الـ frontend (بيعرض اللي جاي من الـ API بس).
- **Tasks:** layout + routing `[H]` · API client typed (OpenAPI generated) `[H]` · SSE service بـ signals `[S]` · charts `[S]` · scenario form + validation `[S]` · report page `[H]`.
- **هتتعلم:** Angular signals، standalone components، RxJS ↔ signals، SSE، OpenAPI codegen.

### M5 — Load test + optimisation + observability
- **Deliverables:** k6/Gatling script (5k concurrent users)، Prometheus + Grafana في الـ compose، benchmark قبل/بعد: (a) pessimistic lock على reserve واحد (b) optimistic + retry (c) sharded reserve sub-accounts، virtual threads on/off.
- **DoD:** جدول نتايج حقيقي (p50/p99/throughput/errors) في `docs/benchmarks.md`؛ صفر invariant violations بعد كل run (reconciliation check)؛ Grafana dashboard screenshot.
- **Tasks:** load script `[H]` · Micrometer metrics مخصوصة `[S]` · sharded reserve `[S+]` · benchmark harness + report `[S]` · compose observability `[H]`.
- **هتتعلم:** hot rows، contention، lock wait، virtual threads، إزاي تقيس صح (warm-up, percentiles).

### M6 — Experiments + launch
- **Deliverables:** Monte Carlo endpoint + UI (survival probability heatmap: uninsured share × contagion)، README (portfolio-writer)، ADRs، demo GIF، deploy اختياري (Render/Fly/VPS)، بوست LinkedIn (li-post + li-human) + carousel (li-carousel).
- **DoD:** README فيه quickstart شغال فعلاً؛ كل رقم في البوست جاي من `benchmarks.md` أو تقرير run حقيقي.
- **Tasks:** experiment runner (parallel runs) `[S]` · heatmap `[S]` · README/ADRs `[S]` · GIF + screenshots `[H]` · LinkedIn post `[S]`.
- **هتتعلم:** Monte Carlo، sensitivity analysis، إزاي تحكي مشروع تقني لـ recruiter.

---

## Skills: الموجود عندك وإيه اللي ممكن نضيفه

**موجودة وهنستخدمها:**
| Skill | فين |
|---|---|
| `fintech-architect` | التصميم ده + ADRs لكل milestone |
| `ledger-guard` | مراجعة إجبارية لأي كود فيه فلوس/تزامن (`[S+]`) |
| `api-and-interface-design` | M1/M2 الـ API contract |
| `openapi-ts-client` | M4 توليد الـ client للـ Angular |
| `frontend-design` / `design-taste-frontend` | M4 شكل الـ dashboard |
| `dataviz` | M4 الـ charts |
| `webapp-testing` | M4 e2e |
| `drawcms` | diagrams للـ README |
| `portfolio-writer`, `li-post`, `li-human`, `li-carousel` | M6 |
| `fintech-interview-coach` | بعد كل milestone: أسئلة interview على اللي اتعمل |
| `skill-creator` | لعمل/تحسين الـ skills |

**ملاحظة:** `fintech-architect` و`ledger-guard` الـ defaults بتاعتهم Python/FastAPI؛ في المشروع ده الـ CLAUDE.md بيقول Java (`BigDecimal`، `long` minor units، JPA/JDBC، JUnit/jqwik) والقواعد نفسها بتنطبق.

**مقترح نضيفها (community — راجعها قبل ما تنزّلها):**
- Spring Boot: `spring-boot-engineer` (jeffallan/claude-skills)، `claude-code-java` (decebals: spring-boot-patterns, jpa-patterns)، `dr-jskill` (jdubois: scaffold Spring Boot + Angular).
- Angular: `angular-developer` الرسمي/شبه الرسمي، أو `angular-best-practices` (signals, standalone, OnPush).
- أو نعمل skills بتوعنا صغيرة (أنضف وأأمن): `spring-money-patterns` (BigDecimal/minor units/locking في JPA) و`concurrency-test-kit` (template لـ test الـ 1000 thread) — هتتعمل جوه M1 لو احتجناها.

**عملناها:** `.claude/skills/run-milestone/` — بتنفذ الـ milestone الجاية بنظام التفويض.
