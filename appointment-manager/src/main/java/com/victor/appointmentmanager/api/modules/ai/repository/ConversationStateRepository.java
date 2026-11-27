package com.victor.appointmentmanager.api.modules.ai.repository;

import com.victor.appointmentmanager.api.modules.ai.entity.ConversationState;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface ConversationStateRepository extends JpaRepository<ConversationState, Long> {

    Optional<ConversationState> findByBusinessIdAndCustomerPhone(Long businessId, String customerPhone);

    /**
     * Borra el estado transitorio del bot de un único cliente. No se anula {@code customer_id}: un borrador a
     * medio armar (confirmación, cancelación, reagendado) quedaría sin cliente y el bot lo continuaría con
     * datos inconsistentes. Sin fila, el bot parte de un estado nuevo en el próximo mensaje.
     */
    @Modifying(flushAutomatically = true)
    @Query("DELETE FROM ConversationState s WHERE s.businessId = :businessId AND s.customerId = :customerId")
    int deleteByBusinessIdAndCustomerId(@Param("businessId") Long businessId,
                                        @Param("customerId") Long customerId);

}
