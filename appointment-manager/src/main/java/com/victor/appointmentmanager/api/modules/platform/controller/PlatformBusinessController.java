package com.victor.appointmentmanager.api.modules.platform.controller;

import com.victor.appointmentmanager.api.common.exception.ApiError;
import com.victor.appointmentmanager.api.common.response.ApiResponse;
import com.victor.appointmentmanager.api.common.response.ResponseFactory;
import com.victor.appointmentmanager.api.modules.platform.dto.CreatePlatformBusinessRequest;
import com.victor.appointmentmanager.api.modules.platform.dto.PlatformBusinessListItemResponse;
import com.victor.appointmentmanager.api.modules.platform.dto.PlatformBusinessResponse;
import com.victor.appointmentmanager.api.modules.platform.service.PlatformBusinessService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/platform/businesses")
@RequiredArgsConstructor
@PreAuthorize("hasRole('SUPER_ADMIN')")
@Tag(name = "Platform", description = "Administración de la plataforma AVNEX (solo SUPER_ADMIN)")
public class PlatformBusinessController {

    private final PlatformBusinessService platformBusinessService;

    @GetMapping
    @Operation(summary = "Listar los negocios (incluido el interno AVNEX) con sus OWNER",
            description = "Paginado (size máximo 100, orden fijo por nombre). Cada negocio incluye la colección "
                    + "de sus OWNER, vacía si no tiene ninguno.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Página de negocios"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "403", description = "El usuario autenticado no es SUPER_ADMIN",
                    content = @Content(schema = @Schema(implementation = ApiError.class)))
    })
    public ApiResponse<Page<PlatformBusinessListItemResponse>> findAll(Pageable pageable) {
        return ResponseFactory.success(platformBusinessService.findAll(pageable));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Crear un negocio y su usuario OWNER",
            description = "No inicia sesión ni devuelve token. El OWNER pertenece solo al negocio creado.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "Negocio creado"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "400", description = "Datos inválidos o zona horaria inválida",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "403", description = "El usuario autenticado no es SUPER_ADMIN",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "409", description = "Ya existe una cuenta con ese email",
                    content = @Content(schema = @Schema(implementation = ApiError.class)))
    })
    public ApiResponse<PlatformBusinessResponse> create(@Valid @RequestBody CreatePlatformBusinessRequest request) {
        return ResponseFactory.created("Negocio creado exitosamente", platformBusinessService.create(request));
    }

}
