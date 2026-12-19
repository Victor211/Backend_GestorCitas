package com.victor.appointmentmanager.api.modules.whatsapp.repository;

import com.victor.appointmentmanager.api.modules.whatsapp.entity.YCloudWebhookEvent;
import com.victor.appointmentmanager.api.modules.whatsapp.enums.YCloudEventStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface YCloudWebhookEventRepository extends JpaRepository<YCloudWebhookEvent, Long> {

    boolean existsByEventId(String eventId);

    boolean existsByBusinessIdAndWamid(Long businessId, String wamid);

    boolean existsByBusinessIdAndProviderMessageId(Long businessId, String providerMessageId);

    Optional<YCloudWebhookEvent> findByEventId(String eventId);

    @Query("SELECT new com.victor.appointmentmanager.api.modules.whatsapp.repository.YCloudDueEvent("
            + "e.id, e.businessId, e.customerPhone) FROM YCloudWebhookEvent e "
            + "WHERE e.processingStatus = :status AND e.nextAttemptAt <= :now ORDER BY e.id")
    List<YCloudDueEvent> findDue(@Param("status") YCloudEventStatus status, @Param("now") Instant now, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM YCloudWebhookEvent e WHERE e.id = :id")
    Optional<YCloudWebhookEvent> findByIdForUpdate(@Param("id") Long id);

}
