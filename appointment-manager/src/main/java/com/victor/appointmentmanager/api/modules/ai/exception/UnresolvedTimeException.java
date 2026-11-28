package com.victor.appointmentmanager.api.modules.ai.exception;

import com.victor.appointmentmanager.api.common.exception.BusinessException;

import java.time.LocalDate;

/**
 * La fecha se entendió pero la hora no pudo resolverse. Conserva la fecha para que el cliente pueda
 * responder solo con la hora. El mensaje ya viene redactado para usarse como respuesta.
 */
public abstract class UnresolvedTimeException extends BusinessException {

    private final LocalDate resolvedDate;

    protected UnresolvedTimeException(String message, LocalDate resolvedDate) {
        super(message);
        this.resolvedDate = resolvedDate;
    }

    public LocalDate getResolvedDate() {
        return resolvedDate;
    }

}
