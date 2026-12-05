package com.victor.appointmentmanager.api.modules.platform.dto;

import com.victor.appointmentmanager.api.shared.enums.BusinessType;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.List;

/** Deliberadamente sin contraseña, hash, sesión ni token. */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class PlatformBusinessListItemResponse {

    private Long id;
    private String name;
    private Boolean active;
    private BusinessType businessType;
    private Instant createdAt;
    /** Todos los OWNER del negocio; lista vacía si no tiene ninguno. */
    private List<Owner> owners;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Owner {

        private Long id;
        private String firstName;
        private String lastName;
        private String email;
        private Boolean active;

    }

}
