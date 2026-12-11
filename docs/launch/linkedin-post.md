# LinkedIn post (drafts, not published)

Attach `docs/media/live-run.gif` or `docs/media/heatmap.png`. Add the repo link before posting.

## Arabic (Egyptian)

لو ودايع بنك رقمي بدأت تخرج بسرعة، البنك هيعيش؟

عملت simulator يجاوب على السؤال ده: آلاف العملاء الـ synthetic بيسحبوا في نفس الوقت، والبنك بيصرف من الكاش، وبعدين يبيع سنداته بخسارة، لحد ما يعدّي الأزمة أو يقع.

في تجربة من 100 run (4 حدود تأمين على الودايع × 5 مستويات عدوى × 5 seeds):
• لما العدوى 1% أو 2% في الساعة، البنك عاش في كل الـ runs
• عند 5% وحد تأمين 0 أو 250 ألف أو مليون دولار، وقع في الـ 5 من 5
• بنفس العدوى وكل الودايع متأمنة، عاش في الـ 5 من 5

والمفاجأة بالنسبة لي: رفع حد التأمين من 0 لمليون دولار ما غيرش عدد الـ runs اللي البنك عاش فيها في الـ model ده، رغم إن الودايع الغير متأمنة نزلت من 100% لـ 65.8%.

الدرس التقني: أغلب الشغل مكانش في الأزمة نفسها، كان في إن الـ ledger ما يغلطش. كل سحب كان بيقفل على صف الكاش بتاع البنك. لما قسمته لـ 16 shard، الـ load test عند 200 user طلع من 43 لـ 250 سحب في الثانية (run واحد لكل حالة على لابتوب واحد). ده اختيار في الإعدادات، والـ default لسه الـ pessimistic locking.

Java 21، Spring Boot، Angular، PostgreSQL.

ده مشروع تعليمي بعملاء وبنوك وهمية، مش model رقابي ولا نصيحة مالية.

لو شغال في fintech: إيه أول حاجة كنت هتضيفها للـ model؟

#fintech #java #springboot

## English

If a digital bank's deposits started leaving fast, would it survive?

I built a simulator for that question. Thousands of synthetic customers withdraw at once. The bank pays from cash, then sells bonds at a loss, until it gets through or fails.

One experiment, 100 runs (4 deposit insurance caps × 5 contagion levels × 5 seeds):
• at 1% or 2% contagion per hour, the bank survived every run
• at 5% with a cap of 0, 250k or 1M USD, it failed 5 out of 5
• at 5% with every deposit insured, it survived 5 out of 5

What surprised me: raising the cap from 0 to 1M USD left the survival counts unchanged in this model, even though uninsured deposits fell from 100% to 65.8%.

The engineering lesson: most of the work was keeping the ledger correct under pressure. Every withdrawal locked the bank's one cash row. Splitting it into 16 shards took the load test at 200 users from 43 to 250 withdrawals per second (one run each, on one laptop). Sharding is an opt-in setting; the default is still pessimistic locking.

Java 21, Spring Boot, Angular, PostgreSQL.

An educational project with synthetic customers and banks. Not a regulatory model and not financial advice.

If you work in fintech, what would you add to the model first?

#fintech #java #springboot
