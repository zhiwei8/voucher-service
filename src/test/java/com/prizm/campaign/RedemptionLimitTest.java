package com.prizm.campaign;

import com.prizm.campaign.dto.RedeemResponse;
import com.prizm.campaign.model.Campaign;
import com.prizm.campaign.repository.CampaignRepository;
import com.prizm.campaign.repository.RedemptionRepository;
import com.prizm.campaign.repository.VoucherRepository;
import com.prizm.campaign.service.AuditClient;
import com.prizm.campaign.service.VoucherService;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.jdbc.Sql;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.springframework.test.context.jdbc.Sql.ExecutionPhase.AFTER_TEST_METHOD;
import static org.springframework.test.context.jdbc.Sql.ExecutionPhase.BEFORE_TEST_METHOD;

/**
 * Per-user redemption limit.
 *
 * The H2 database (mem:campaigndb, DB_CLOSE_DELAY=-1) is shared by every Spring
 * context in the test JVM, so we reset it before AND after each test: before so
 * each test starts from seed data, after so other test classes don't see our writes.
 *
 * Seed data used here (see data.sql):
 *   campaign 1: active vouchers RAYA-0001/0002/0003/0006, remaining_stock 100;
 *               user-99 already has 2 redemption rows (RAYA-0004 redeemed, RAYA-0005 voided)
 *   campaign 2: active vouchers MRDK-0001/0002
 */
@SpringBootTest
@Sql(scripts = {"/schema.sql", "/data.sql"}, executionPhase = BEFORE_TEST_METHOD)
@Sql(scripts = {"/schema.sql", "/data.sql"}, executionPhase = AFTER_TEST_METHOD)
class RedemptionLimitTest {

    @MockBean
    private AuditClient auditClient;

    @Autowired
    private VoucherService voucherService;

    @Autowired
    private CampaignRepository campaignRepository;

    @Autowired
    private VoucherRepository voucherRepository;

    @Autowired
    private RedemptionRepository redemptionRepository;

    @Test
    void existingCampaignsDefaultToLimitOfTwo() {
        List<Campaign> campaigns = campaignRepository.findAll();

        assertEquals(3, campaigns.size());
        for (Campaign c : campaigns) {
            assertEquals(2, c.getMaxRedemptionsPerUser(),
                    "campaign " + c.getId() + " should default to 2");
        }
    }

    @Test
    void seededUserAtLimitIsRejectedIncludingVoidedRedemption() {
        RedeemResponse res = voucherService.redeem("RAYA-0001", "user-99");

        assertLimitRejected(res, 2);
        // Rejection has no side effects.
        assertEquals("ACTIVE", voucherRepository.findByCode("RAYA-0001").getStatus());
        assertEquals(100, campaignRepository.findById(1L).orElseThrow().getRemainingStock());
        assertEquals(2, redemptionRepository.countByCampaignIdAndUserId(1L, "user-99"));
    }

    @Test
    void userCanRedeemUpToLimitThenIsRejected() {
        assertOk(voucherService.redeem("RAYA-0001", "user-a"));
        assertOk(voucherService.redeem("RAYA-0002", "user-a"));

        assertLimitRejected(voucherService.redeem("RAYA-0003", "user-a"), 2);
    }

    @Test
    void limitIsPerCampaign() {
        assertOk(voucherService.redeem("RAYA-0001", "user-a"));
        assertOk(voucherService.redeem("RAYA-0002", "user-a"));

        assertOk(voucherService.redeem("MRDK-0001", "user-a"));
    }

    @Test
    void limitIsPerUser() {
        assertOk(voucherService.redeem("RAYA-0001", "user-a"));
        assertOk(voucherService.redeem("RAYA-0002", "user-a"));

        assertOk(voucherService.redeem("RAYA-0003", "user-b"));
    }

    @Test
    void customLimitIsHonoured() {
        Campaign campaign2 = campaignRepository.findById(2L).orElseThrow();
        campaign2.setMaxRedemptionsPerUser(1);
        campaignRepository.save(campaign2);

        assertOk(voucherService.redeem("MRDK-0001", "user-a"));
        assertLimitRejected(voucherService.redeem("MRDK-0002", "user-a"), 1);
    }

    @Test
    void auditIsSentForSuccessfulRedeemButNotForLimitRejection() {
        assertOk(voucherService.redeem("RAYA-0001", "user-a"));
        verify(auditClient, times(1)).recordRedemption("ACME", "RAYA-0001", "user-a");

        assertLimitRejected(voucherService.redeem("RAYA-0002", "user-99"), 2);
        verifyNoMoreInteractions(auditClient);
    }

    // Repeated so a race shows up reliably rather than by luck.
    @RepeatedTest(value = 10, name = "{displayName} {currentRepetition}/{totalRepetitions}")
    void concurrentRedeemsBySameUserRespectLimit() throws Exception {
        List<Callable<RedeemResponse>> calls = List.of(
                () -> voucherService.redeem("RAYA-0001", "user-c"),
                () -> voucherService.redeem("RAYA-0002", "user-c"),
                () -> voucherService.redeem("RAYA-0003", "user-c"),
                () -> voucherService.redeem("RAYA-0006", "user-c"));

        List<RedeemResponse> results = runConcurrently(calls);

        assertEquals(2, countOk(results), "results: " + messages(results));
        assertEquals(2, redemptionRepository.countByCampaignIdAndUserId(1L, "user-c"));
        // Two concurrent successes must both decrement stock (no lost update): 100 -> 98.
        assertEquals(98, campaignRepository.findById(1L).orElseThrow().getRemainingStock());
    }

    @RepeatedTest(value = 10, name = "{displayName} {currentRepetition}/{totalRepetitions}")
    void concurrentRedeemsOfSameVoucherSucceedOnce() throws Exception {
        List<Callable<RedeemResponse>> calls = List.of(
                () -> voucherService.redeem("RAYA-0001", "user-d1"),
                () -> voucherService.redeem("RAYA-0001", "user-d2"),
                () -> voucherService.redeem("RAYA-0001", "user-d3"),
                () -> voucherService.redeem("RAYA-0001", "user-d4"));

        List<RedeemResponse> results = runConcurrently(calls);

        assertEquals(1, countOk(results), "results: " + messages(results));
        for (RedeemResponse r : results) {
            if (!"OK".equals(r.getResult())) {
                assertEquals("Voucher already redeemed", r.getMessage());
            }
        }
        Long voucherId = voucherRepository.findByCode("RAYA-0001").getId();
        assertEquals(1, redemptionRepository.findByVoucherId(voucherId).size());
        assertEquals(99, campaignRepository.findById(1L).orElseThrow().getRemainingStock());
    }

    /**
     * Runs all calls on separate threads, released at the same instant by a latch.
     * An exception (e.g. a lock timeout) is turned into a FAILED response so it
     * counts as "not OK" instead of aborting the test.
     */
    private static List<RedeemResponse> runConcurrently(List<Callable<RedeemResponse>> calls)
            throws Exception {
        int n = calls.size();
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<RedeemResponse>> futures = new ArrayList<>();
            for (Callable<RedeemResponse> call : calls) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        return call.call();
                    } catch (Exception e) {
                        return RedeemResponse.fail("EXCEPTION: " + e);
                    }
                }));
            }
            ready.await(5, TimeUnit.SECONDS);
            start.countDown();

            List<RedeemResponse> results = new ArrayList<>();
            for (Future<RedeemResponse> f : futures) {
                results.add(f.get(10, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static long countOk(List<RedeemResponse> results) {
        return results.stream().filter(r -> "OK".equals(r.getResult())).count();
    }

    private static List<String> messages(List<RedeemResponse> results) {
        return results.stream()
                .map(r -> r.getResult() + (r.getMessage() == null ? "" : " (" + r.getMessage() + ")"))
                .toList();
    }

    private static void assertOk(RedeemResponse res) {
        assertEquals("OK", res.getResult(), "unexpected failure: " + res.getMessage());
    }

    private static void assertLimitRejected(RedeemResponse res, int limit) {
        assertEquals("FAILED", res.getResult());
        assertEquals("Redemption limit reached: a user may redeem at most " + limit
                + " voucher(s) in this campaign", res.getMessage());
    }
}
