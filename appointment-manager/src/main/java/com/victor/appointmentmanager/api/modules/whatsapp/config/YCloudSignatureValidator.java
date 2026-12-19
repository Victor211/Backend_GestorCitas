package com.victor.appointmentmanager.api.modules.whatsapp.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Valida el encabezado {@code YCloud-Signature: t=<segundos unix>,s=<hex>}, donde la firma es
 * HMAC-SHA256 de {@code t + "." + cuerpo original} con el secreto del endpoint.
 *
 * <p>Protección contra repetición en dos capas: aquí se rechazan firmas fuera de la ventana temporal,
 * y dentro de la ventana un evento ya admitido no vuelve a procesarse (unicidad en
 * {@code ycloud_webhook_events}).
 */
@Component
@Slf4j
public class YCloudSignatureValidator {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final Pattern HEADER = Pattern.compile(
            "^\\s*t\\s*=\\s*([0-9]{1,12})\\s*,\\s*s\\s*=\\s*([0-9a-fA-F]{64})\\s*$");

    private final YCloudProperties properties;
    private final Clock clock;

    @Autowired
    public YCloudSignatureValidator(YCloudProperties properties) {
        this(properties, Clock.systemUTC());
    }

    YCloudSignatureValidator(YCloudProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public boolean isValid(byte[] rawBody, String signatureHeader) {
        String secret = properties.getWebhookSecret();
        if (!StringUtils.hasText(secret)) {
            log.warn("Webhook de YCloud rechazado: YCLOUD_WEBHOOK_SECRET no está configurado");
            return false;
        }
        if (rawBody == null || signatureHeader == null) {
            log.warn("Webhook de YCloud rechazado: falta el cuerpo o el encabezado de firma");
            return false;
        }
        Matcher header = HEADER.matcher(signatureHeader);
        if (!header.matches()) {
            log.warn("Webhook de YCloud rechazado: encabezado de firma malformado");
            return false;
        }

        String timestamp = header.group(1);
        byte[] provided = HexFormat.of().parseHex(header.group(2));
        if (!MessageDigest.isEqual(provided, sign(secret, timestamp, rawBody))) {
            log.warn("Webhook de YCloud rechazado: firma inválida");
            return false;
        }

        long ageSeconds = clock.instant().getEpochSecond() - Long.parseLong(timestamp);
        if (ageSeconds > properties.getWebhookTolerance().toSeconds()
                || -ageSeconds > properties.getWebhookFutureTolerance().toSeconds()) {
            log.warn("Webhook de YCloud rechazado: timestamp fuera de la ventana permitida. antigüedadSegundos={}",
                    ageSeconds);
            return false;
        }
        return true;
    }

    private static byte[] sign(String secret, String timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(rawBody);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("No se pudo calcular la firma HMAC de YCloud", ex);
        }
    }

}
