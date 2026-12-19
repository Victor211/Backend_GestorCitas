package com.victor.appointmentmanager.api.modules.whatsapp.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Configuración de YCloud. Las credenciales son opcionales: sin ellas el backend arranca igual y los
 * negocios con proveedor META no se ven afectados. Deliberadamente sin {@code toString}, para que
 * los secretos no terminen en un log.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.ycloud")
public class YCloudProperties {

    private String apiKey = "";
    private String webhookSecret = "";
    private String baseUrl = "https://api.ycloud.com/v2";

    /**
     * Antigüedad máxima aceptada del timestamp de la firma. YCloud reintenta durante unas 5 h 36 min
     * y no documenta si vuelve a firmar cada reintento, así que por defecto cubre toda esa ventana.
     */
    private Duration webhookTolerance = Duration.ofHours(6);
    /** Adelanto máximo aceptado del timestamp, por diferencias de reloj. */
    private Duration webhookFutureTolerance = Duration.ofMinutes(5);
    private boolean webhookWorkerEnabled = true;
    private Duration webhookPollInterval = Duration.ofSeconds(15);
    /** Conversaciones que se pueden estar respondiendo a la vez. */
    private int webhookWorkers = 4;
    /** Un mensaje más viejo que esto se guarda, pero el bot no lo responde. */
    private Duration replyMaxAge = Duration.ofMinutes(15);

}
