# Per-user redemption limit - NOTES

**Screen recording:** https://drive.google.com/file/d/1tvzfnJov8p02CZ0xpZ1L4L-QWMM16FvY/view?usp=sharing

Each campaign now limits how many vouchers a single user can redeem. Existing campaigns default to **2**. A redeem over the limit is rejected with a clear message.

**Time spent:** about 2.5 hours of work (16:05-18:45), plus setup before that.

## How to run

```
./gradlew test       # 30 tests, including the concurrency tests
./gradlew bootRun    # then, for example:
curl -X POST "http://localhost:8080/vouchers/RAYA-0001/redeem?userId=user-99"
# -> FAILED: "Redemption limit reached: a user may redeem at most 2 voucher(s) in this campaign"
```

---

## 1. What I changed and why

- **New column `campaign.max_redemptions_per_user`** (`DEFAULT 2`, `CHECK >= 1`)
  - Each campaign has its own limit. The default gives existing campaigns 2, as asked.
  - The `Campaign` entity also defaults to 2, because Hibernate writes every column on insert, so the database default wouldn't apply to campaigns created in code.
  - Added an index on `redemption(campaign_id, user_id)` for the new count.

- **The rule:** a redeem fails when the user already has `limit` redemptions in that campaign.
  - It keeps the existing style: HTTP 200, `result: FAILED`, a clear message.
  - It's the last check, so existing failure messages keep their priority.

- **Voided redemptions count toward the limit.**
  - `/void` has no auth and doesn't check status, so if voids didn't count, a user could redeem, void and redeem again with no real limit.
  - Trade-off: the seeded `user-99` is already at the limit.

- **`redeem` is now one transaction that locks the campaign row first** (`SELECT ... FOR UPDATE`).
  - Without a lock, parallel requests all read "0 used" and all get through.
  - The lock lives in the database, so it works across several instances that share one.
  - The voucher is loaded *after* the lock. Otherwise Hibernate hands back an old cached copy.
  - Bonus: this also fixes two races that already existed (one voucher redeemed twice, lost stock updates).

- **Audit runs after commit**, so it only fires for saved redemptions and never holds the lock. Its error log now includes the exception.

- **Tests** (`RedemptionLimitTest`): the default, user-99, up to the limit then rejected, per user, per campaign, a custom limit, audit on success only, plus two concurrency tests (4 parallel requests, repeated 10 times).

**How I know it works:** I committed the concurrency tests while they were still failing on the simple version (4 OKs where the limit was 2, and 4 users redeeming one voucher). After adding the lock, all 30 tests pass. A manual curl check matched: user-99 blocked, a new user blocked on the 3rd redeem, still blocked after a void.

## 2. Noticed but deliberately did not change

Kept out to keep the change focused on the feature:

- **One in-memory H2 per instance.** With 3 instances, each has its own stock and limits. That needs a shared database first.
- **Lock timeout.** H2 returns a 500; Postgres would wait without limit. That needs a set timeout and a handled `FAILED` response, best done with the real database.
- **`/void`.** No auth, no status check, no stock return, no lock. Fixing it needs a business decision on what void means; counting voids covers the risk for this feature.
- **Hard-coded audit API key**, already in git history. It must be rotated by its owners, not just moved in code. The audit call also has no timeout.
- **Schema gaps.** No unique `voucher.code`, no foreign keys, and a missing campaign gives a 500. Changing these needs a migration and a data check.
- **API contract.** Failures always return HTTP 200 with no reason code, and `userId` isn't validated. The storefront depends on this, so changes need agreeing with that team.
- **Seed data and schema changes.** Seed stock doesn't match the seeded redemptions, and changes go straight into `schema.sql`. Production would use Flyway or Liquibase.

## 3. What I'd do next with another day

1. Shared Postgres with Flyway, unique constraints, and a lock timeout that returns `FAILED`.
2. Protect `/void`, then decide again whether voided redemptions should count.
3. For busy campaigns, a per-user counter row and an atomic stock update instead of the campaign-wide lock.
4. Safer audit: timeouts, async or outbox, and a rotated key kept in secret config.
5. A reason code in the response, and a way for admins to set a campaign's limit.

---

## How I worked

- **Getting up to speed:** I know Java and Spring, so I used the AI to walk through the redeem flow and list the risks, then checked everything by running the app and the tests myself. The main thing I refreshed was Hibernate's cache returning a stale entity.
- **AI:** `ai-log.md` is the full working session, and all the code was written there. I planned the approach in a separate AI chat beforehand. During the work I used another assistant as a second opinion and for setup, git and privacy checks, and it helped me draft parts of these notes. Neither is included, as both contain unrelated private material.

## Reflections

**What did you get wrong first, and how did you notice?**
My first version was a simple count-then-check. It passed every normal test, so it looked done. When I ran 4 requests at the same time, all 4 got through instead of 2, and 4 users could all redeem the same voucher. So I committed those failing tests first, then fixed it with a lock.

**Which AI suggestion did you reject, and why?**
The AI suggested voided redemptions should not count, since "void" sounds like a cancellation. I disagreed: `/void` has no auth and doesn't check status, so a user could redeem, void and redeem again with no real limit. I also turned down logging every limit rejection, because it would put user ids in the logs.

**What took longest?**
Getting the locking right, not writing the code. Choosing the approach and working out that the voucher must be loaded after the lock took about 45 minutes; the implementation took about half that.
