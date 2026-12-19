package com.victor.appointmentmanager.api.modules.whatsapp.controller;

import com.victor.appointmentmanager.api.modules.whatsapp.config.YCloudSignatureValidator;
import com.victor.appointmentmanager.api.modules.whatsapp.service.impl.YCloudEventWorker;
import com.victor.appointmentmanager.api.modules.whatsapp.service.impl.YCloudWebhookIntake;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/webhooks/ycloud")
@RequiredArgsConstructor
@Tag(name = "YCloud Webhooks", description = "Endpoint invocado por YCloud. No requiere Bearer JWT: "
        + "se protege validando la firma HMAC del header YCloud-Signature.")
public class YCloudWebhookController {

    private final YCloudSignatureValidator signatureValidator;
    private final YCloudWebhookIntake intake;
    private final YCloudEventWorker worker;

    /** El cuerpo se recibe como bytes: la firma se calcula sobre exactamente lo que llegó. */
    @PostMapping
    @SecurityRequirements
    @Operation(summary = "Recepción de eventos de YCloud",
            description = "Responde 200 recién cuando el evento quedó guardado (o no hay nada que guardar) "
                    + "y lo procesa en segundo plano. 403 si la firma no es válida, 400 si el evento es inválido.")
    public ResponseEntity<Void> receive(
            @RequestHeader(value = "YCloud-Signature", required = false) String signature,
            @RequestBody(required = false) byte[] rawBody) {

        if (!signatureValidator.isValid(rawBody, signature)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        YCloudWebhookIntake.Result result = intake.admit(rawBody);
        if (result == YCloudWebhookIntake.Result.INVALID) {
            return ResponseEntity.badRequest().build();
        }
        if (result == YCloudWebhookIntake.Result.QUEUED) {
            worker.wakeUp();
        }
        return ResponseEntity.ok().build();
    }

}
