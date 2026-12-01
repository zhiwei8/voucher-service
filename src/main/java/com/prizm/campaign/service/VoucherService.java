package com.prizm.campaign.service;

import com.prizm.campaign.dto.RedeemResponse;
import com.prizm.campaign.model.Campaign;
import com.prizm.campaign.model.Redemption;
import com.prizm.campaign.model.Voucher;
import com.prizm.campaign.repository.CampaignRepository;
import com.prizm.campaign.repository.RedemptionRepository;
import com.prizm.campaign.repository.VoucherRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Date;

@Service
public class VoucherService {

    private static final Logger log = LoggerFactory.getLogger(VoucherService.class);

    @Autowired
    private VoucherRepository voucherRepository;

    @Autowired
    private CampaignRepository campaignRepository;

    @Autowired
    private RedemptionRepository redemptionRepository;

    @Autowired
    private AuditClient auditClient;

    @Transactional
    public RedeemResponse redeem(String code, String userId) {

        // Lock the campaign row first, then load the voucher. Every redeem in this
        // campaign queues on the same lock, so the voucher status, stock and per-user
        // count we read below cannot change until we commit. The voucher must not be
        // loaded as an entity before the lock: the persistence context would hand back
        // that stale copy on any later read in this transaction.
        Long campaignId = voucherRepository.findCampaignIdByCode(code);
        if (campaignId == null) {
            return RedeemResponse.fail("Voucher not found");
        }

        Campaign campaign = campaignRepository.findByIdForUpdate(campaignId).orElseThrow();

        Voucher voucher = voucherRepository.findByCode(code);

        if ("REDEEMED".equals(voucher.getStatus())) {
            return RedeemResponse.fail("Voucher already redeemed");
        }

        if ("VOID".equals(voucher.getStatus())) {
            return RedeemResponse.fail("Voucher is void");
        }

        if (!campaign.isActive()) {
            return RedeemResponse.fail("Campaign is not active");
        }

        if (campaign.getRemainingStock() <= 0) {
            return RedeemResponse.fail("Campaign out of stock");
        }

        // Voided redemptions still count: /void is unauthenticated, so excluding them
        // would allow redeem -> void -> redeem around the limit.
        long used = redemptionRepository.countByCampaignIdAndUserId(campaign.getId(), userId);
        if (used >= campaign.getMaxRedemptionsPerUser()) {
            return RedeemResponse.fail("Redemption limit reached: a user may redeem at most "
                    + campaign.getMaxRedemptionsPerUser() + " voucher(s) in this campaign");
        }

        voucher.setStatus("REDEEMED");
        voucher.setRedeemedBy(userId);
        voucher.setRedeemedAt(new Date());
        voucherRepository.save(voucher);

        campaign.setRemainingStock(campaign.getRemainingStock() - 1);
        campaignRepository.save(campaign);

        Redemption redemption = new Redemption(
                voucher.getId(), campaign.getId(), userId, new Date());
        redemptionRepository.save(redemption);

        // Send the audit event only once the redemption is committed, and after the
        // campaign lock is released, so a slow audit endpoint can't block other redeems.
        String clientCode = campaign.getClientCode();
        String voucherCode = voucher.getCode();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    auditClient.recordRedemption(clientCode, voucherCode, userId);
                } catch (Exception e) {
                    log.error("audit call failed", e);
                }
            }
        });

        return RedeemResponse.ok(voucher.getCode(), campaign.getRemainingStock());
    }

    public RedeemResponse voidVoucher(String code) {
        Voucher voucher = voucherRepository.findByCode(code);
        if (voucher == null) {
            return RedeemResponse.fail("Voucher not found");
        }
        voucher.setStatus("VOID");
        voucherRepository.save(voucher);
        return RedeemResponse.ok(voucher.getCode(), null);
    }
}
