package com.victor.appointmentmanager.api.modules.conversations.repository;

import com.victor.appointmentmanager.api.modules.conversations.entity.Conversation;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface ConversationRepository extends JpaRepository<Conversation, Long> {

    Optional<Conversation> findByBusinessIdAndSenderPhone(Long businessId, String senderPhone);

    Page<Conversation> findByBusinessIdAndArchivedAtIsNull(Long businessId, Pageable pageable);

    Page<Conversation> findByBusinessIdAndArchivedAtIsNotNull(Long businessId, Pageable pageable);

    Optional<Conversation> findByIdAndBusinessId(Long id, Long businessId);

    /** Desvincula a un único cliente de las conversaciones de su negocio; conserva el resto de la fila. */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE Conversation c SET c.customerId = NULL "
            + "WHERE c.businessId = :businessId AND c.customerId = :customerId")
    int clearCustomerReference(@Param("businessId") Long businessId, @Param("customerId") Long customerId);

}
