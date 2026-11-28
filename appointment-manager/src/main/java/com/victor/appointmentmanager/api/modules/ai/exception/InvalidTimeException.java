package com.victor.appointmentmanager.api.modules.ai.exception;

import java.time.LocalDate;

/** La hora indicada no existe (ej. "a las 25") o no puede tomarse sin aclaración ("12 de la noche"). */
public class InvalidTimeException extends UnresolvedTimeException {

    public InvalidTimeException(LocalDate resolvedDate) {
        super("La hora indicada no es válida. ¿A qué hora te gustaría?\n\nPor ejemplo: \"15:00\" o \"10:30\"",
                resolvedDate);
    }

}
