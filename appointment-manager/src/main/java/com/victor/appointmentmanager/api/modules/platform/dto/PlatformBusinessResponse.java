package com.victor.appointmentmanager.api.modules.platform.dto;

import com.victor.appointmentmanager.api.modules.users.enums.UserRole;
import com.victor.appointmentmanager.api.shared.enums.BusinessType;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** Deliberadamente sin contraseña, hash, sesión ni token. */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class PlatformBusinessResponse {

    private Long id;
    private String name;
    private String phone;
    private String email;
    private String address;
    private String timezone;
    private BusinessType businessType;
    private Boolean active;
    private Instant createdAt;
    private Owner owner;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Owner {

        private Long id;
        private String firstName;
        private String lastName;
        private String email;
        private UserRole role;
        private Boolean active;

    }

}
