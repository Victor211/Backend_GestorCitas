package com.victor.appointmentmanager.api.modules.platform.dto;

import com.victor.appointmentmanager.api.modules.users.enums.UserRole;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class PlatformAdminResponse {

    private Long id;
    private String firstName;
    private String lastName;
    private String email;
    private UserRole role;

}
