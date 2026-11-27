package com.victor.appointmentmanager.api.common.audit;

import com.victor.appointmentmanager.api.security.AuthenticatedUser;
import com.victor.appointmentmanager.api.security.CurrentUserProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Log de auditoría de eliminaciones definitivas. Se emite recién después del commit, para no registrar
 * como exitosa una transacción que luego se revierte. No incluye tokens, datos personales ni contenido
 * de conversaciones: solo identificadores y rol.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PermanentDeletionAuditLogger {

    private final CurrentUserProvider currentUserProvider;

    public void recordAfterCommit(String entityType, Long entityId, Long businessId) {
        AuthenticatedUser user = currentUserProvider.getCurrentUser();
        Long userId = user.getUserId();
        String role = user.getRole().name();

        Runnable emit = () -> log.info(
                "PERMANENT_DELETE entityType={} entityId={} businessId={} userId={} role={} result=SUCCESS",
                entityType, entityId, businessId, userId, role);

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    emit.run();
                }
            });
        } else {
            emit.run();
        }
    }

}
