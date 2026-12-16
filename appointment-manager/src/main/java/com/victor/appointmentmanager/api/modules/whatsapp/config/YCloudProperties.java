package com.victor.appointmentmanager.api.modules.whatsapp.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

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

}
