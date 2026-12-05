package com.victor.appointmentmanager.api.modules.platform.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.victor.appointmentmanager.api.shared.enums.BusinessType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.nio.charset.StandardCharsets;

/**
 * Alta de un negocio y su OWNER desde la plataforma. No acepta rol ni businessId: el rol siempre es OWNER y
 * el negocio es el recién creado. Sin @ToString a propósito, para que la contraseña nunca llegue a un log.
 */
@Getter
@Setter
@NoArgsConstructor
public class CreatePlatformBusinessRequest {

    @NotNull
    @Valid
    private BusinessData business;

    @NotNull
    @Valid
    private OwnerData owner;

    @Getter
    @Setter
    @NoArgsConstructor
    public static class BusinessData {

        @NotBlank
        @Size(min = 2, max = 150)
        private String name;

        @NotBlank
        @Size(max = 30)
        private String phone;

        @Email
        @Size(max = 150)
        private String email;

        @Size(max = 255)
        private String address;

        @NotBlank
        private String timezone;

        /** Opcional: APPOINTMENTS por defecto. */
        private BusinessType businessType;

    }

    @Getter
    @Setter
    @NoArgsConstructor
    public static class OwnerData {

        private static final int BCRYPT_MAX_BYTES = 72;

        @NotBlank
        @Size(min = 2, max = 100)
        private String firstName;

        @NotBlank
        @Size(min = 2, max = 100)
        private String lastName;

        @NotBlank
        @Email
        @Size(max = 150)
        private String email;

        @NotBlank
        @Size(min = 8, max = 72)
        private String password;

        // BCrypt solo considera los primeros 72 bytes: se rechaza en vez de truncar en silencio.
        @JsonIgnore
        @AssertTrue(message = "La contraseña no puede superar los 72 bytes")
        public boolean isPasswordWithinBcryptLimit() {
            return password == null || password.getBytes(StandardCharsets.UTF_8).length <= BCRYPT_MAX_BYTES;
        }

    }

}
