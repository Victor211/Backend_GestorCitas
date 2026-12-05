package com.victor.appointmentmanager.api.modules.appointments.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class CreateAppointmentRequest {

    @NotNull
    private Long customerId;

    @NotNull
    private Long employeeId;

    @NotNull
    private Long serviceId;

    @NotNull
    private Instant startAt;

    @Min(1)
    @Schema(description = "Cantidad de horas (o bloques del tipo de espacio) en alquiler de espacios. "
            + "Opcional, 1 por defecto; en un negocio de turnos solo se admite 1.", nullable = true, example = "2")
    private Integer units;

    @Size(max = 500)
    private String notes;

}
