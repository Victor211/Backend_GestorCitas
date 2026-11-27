package com.victor.appointmentmanager.api.modules.platform.controller;

import com.victor.appointmentmanager.api.common.response.ApiResponse;
import com.victor.appointmentmanager.api.common.response.ResponseFactory;
import com.victor.appointmentmanager.api.modules.platform.dto.PlatformAdminResponse;
import com.victor.appointmentmanager.api.modules.users.entity.User;
import com.victor.appointmentmanager.api.modules.users.repository.UserRepository;
import com.victor.appointmentmanager.api.security.CurrentUserProvider;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/platform")
@RequiredArgsConstructor
@PreAuthorize("hasRole('SUPER_ADMIN')")
@Tag(name = "Platform", description = "Administración de la plataforma AVNEX (solo SUPER_ADMIN)")
public class PlatformController {

    private final CurrentUserProvider currentUserProvider;
    private final UserRepository userRepository;

    @GetMapping("/me")
    @Transactional(readOnly = true)
    @Operation(summary = "Datos básicos del administrador de plataforma autenticado")
    public ApiResponse<PlatformAdminResponse> me() {
        Long userId = currentUserProvider.getCurrentUser().getUserId();
        User user = userRepository.findByIdAndActiveTrue(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "No autenticado"));
        return ResponseFactory.success(new PlatformAdminResponse(
                user.getId(), user.getFirstName(), user.getLastName(), user.getEmail(), user.getRole()));
    }

}
