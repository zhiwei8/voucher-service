package com.prizm.campaign;

import com.prizm.campaign.model.Campaign;
import com.prizm.campaign.repository.CampaignRepository;
import com.prizm.campaign.service.AuditClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.jdbc.Sql;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.context.jdbc.Sql.ExecutionPhase.AFTER_TEST_METHOD;
import static org.springframework.test.context.jdbc.Sql.ExecutionPhase.BEFORE_TEST_METHOD;

/**
 * Per-user redemption limit.
 *
 * The H2 database (mem:campaigndb, DB_CLOSE_DELAY=-1) is shared by every Spring
 * context in the test JVM, so we reset it before AND after each test: before so
 * each test starts from seed data, after so other test classes don't see our writes.
 */
@SpringBootTest
@Sql(scripts = {"/schema.sql", "/data.sql"}, executionPhase = BEFORE_TEST_METHOD)
@Sql(scripts = {"/schema.sql", "/data.sql"}, executionPhase = AFTER_TEST_METHOD)
class RedemptionLimitTest {

    @MockBean
    private AuditClient auditClient;

    @Autowired
    private CampaignRepository campaignRepository;

    @Test
    void existingCampaignsDefaultToLimitOfTwo() {
        List<Campaign> campaigns = campaignRepository.findAll();

        assertEquals(3, campaigns.size());
        for (Campaign c : campaigns) {
            assertEquals(2, c.getMaxRedemptionsPerUser(),
                    "campaign " + c.getId() + " should default to 2");
        }
    }
}
