package com.prizm.campaign.repository;

import com.prizm.campaign.model.Voucher;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface VoucherRepository extends JpaRepository<Voucher, Long> {

    Voucher findByCode(String code);

    List<Voucher> findByCampaignId(Long campaignId);

    // Scalar projection: returns the id without loading (and caching) the Voucher entity,
    // so the entity can be loaded for the first time after the campaign lock is held.
    @Query("select v.campaignId from Voucher v where v.code = :code")
    Long findCampaignIdByCode(@Param("code") String code);
}
