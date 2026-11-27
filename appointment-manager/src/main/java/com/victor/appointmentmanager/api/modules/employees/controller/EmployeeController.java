package com.victor.appointmentmanager.api.modules.employees.controller;

import com.victor.appointmentmanager.api.common.exception.ApiError;
import com.victor.appointmentmanager.api.common.filter.ActiveFilter;
import com.victor.appointmentmanager.api.common.response.ApiResponse;
import com.victor.appointmentmanager.api.common.response.ResponseFactory;
import com.victor.appointmentmanager.api.modules.employees.dto.request.CreateEmployeeRequest;
import com.victor.appointmentmanager.api.modules.employees.dto.request.UpdateEmployeeRequest;
import com.victor.appointmentmanager.api.modules.employees.dto.response.EmployeeResponse;
import com.victor.appointmentmanager.api.modules.employees.service.EmployeeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/employees")
@RequiredArgsConstructor
@Tag(name = "Employees", description = "Gestión de los empleados del negocio")
public class EmployeeController {

    private final EmployeeService employeeService;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Crear un nuevo empleado",
            description = "Los serviceIds deben pertenecer al Business autenticado y corresponder a Services "
                    + "activos; de lo contrario la operación se rechaza.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "201", description = "Empleado creado"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "400", description = "Datos inválidos o serviceIds vacío",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "404", description = "Negocio no encontrado, o algún Service no existe, "
                            + "está inactivo o pertenece a otro negocio",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "409", description = "Ya existe un empleado con ese teléfono en el negocio",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "500", description = "Error interno del servidor",
                    content = @Content(schema = @Schema(implementation = ApiError.class)))
    })
    public ApiResponse<EmployeeResponse> create(@Valid @RequestBody CreateEmployeeRequest request) {
        EmployeeResponse created = employeeService.create(request);
        return ResponseFactory.created("Empleado creado exitosamente", created);
    }

    @GetMapping
    @Operation(summary = "Listar empleados activos, con paginación y búsqueda opcional por nombre")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200", description = "Listado obtenido correctamente"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "500", description = "Error interno del servidor",
                    content = @Content(schema = @Schema(implementation = ApiError.class)))
    })
    public ApiResponse<Page<EmployeeResponse>> findAll(
            @Parameter(description = "Filtro parcial por nombre, ignorando mayúsculas/minúsculas")
            @RequestParam(required = false) String firstName,
            @Parameter(description = "Estado: true (por defecto, solo activos), false (solo inactivos) o all")
            @RequestParam(required = false) String active,
            Pageable pageable) {
        Page<EmployeeResponse> page = employeeService.findAll(firstName, ActiveFilter.parse(active), pageable);
        return ResponseFactory.success(page);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Obtener un empleado por su id")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200", description = "Empleado encontrado"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "404", description = "Empleado no encontrado",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "500", description = "Error interno del servidor",
                    content = @Content(schema = @Schema(implementation = ApiError.class)))
    })
    public ApiResponse<EmployeeResponse> findById(@PathVariable Long id) {
        return ResponseFactory.success(employeeService.findById(id));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Actualizar un empleado existente",
            description = "serviceIds reemplaza por completo las asignaciones anteriores del empleado. "
                    + "Deben pertenecer al Business autenticado y corresponder a Services activos.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200", description = "Empleado actualizado"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "400", description = "Datos inválidos o serviceIds vacío",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "404", description = "Empleado no encontrado, o algún Service no existe, "
                            + "está inactivo o pertenece a otro negocio",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "409", description = "Ya existe un empleado con ese teléfono en el negocio",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "500", description = "Error interno del servidor",
                    content = @Content(schema = @Schema(implementation = ApiError.class)))
    })
    public ApiResponse<EmployeeResponse> update(@PathVariable Long id,
                                                 @Valid @RequestBody UpdateEmployeeRequest request) {
        EmployeeResponse updated = employeeService.update(id, request);
        return ResponseFactory.success("Empleado actualizado exitosamente", updated);
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Desactivar (eliminación lógica) un empleado",
            description = "Se rechaza con 409 si ya está inactivo o tiene citas futuras pendientes.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200", description = "Empleado eliminado"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "404", description = "Empleado no encontrado",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "500", description = "Error interno del servidor",
                    content = @Content(schema = @Schema(implementation = ApiError.class)))
    })
    public ApiResponse<Void> delete(@PathVariable Long id) {
        employeeService.delete(id);
        return ResponseFactory.success("Empleado eliminado exitosamente", null);
    }

    @DeleteMapping("/{id}/permanent")
    @PreAuthorize("hasAnyRole('OWNER','ADMIN')")
    @Operation(summary = "Eliminar definitivamente un empleado (irreversible)",
            description = "Solo OWNER y ADMIN. El empleado debe estar inactivo y sin citas de ningún estado. "
                    + "Elimina también sus horarios y sus asignaciones de servicios, sin tocar los servicios.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200", description = "Empleado eliminado definitivamente"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "401", description = "No autenticado",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "403", description = "Rol sin permiso",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "404", description = "Empleado inexistente o de otro negocio",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "409", description = "Empleado activo o con citas asociadas",
                    content = @Content(schema = @Schema(implementation = ApiError.class)))
    })
    public ApiResponse<Void> deletePermanently(@PathVariable Long id) {
        employeeService.deletePermanently(id);
        return ResponseFactory.success("Empleado eliminado definitivamente", null);
    }

    @PatchMapping("/{id}/activate")
    @Operation(summary = "Reactivar un empleado inactivo",
            description = "Conserva el id, horarios y citas históricas. Los servicios inactivos que tuviera "
                    + "asignados se descartan; si no le queda ninguno activo responde 409.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200", description = "Empleado reactivado"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "404", description = "Empleado no encontrado",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "409", description = "El empleado ya está activo o no tiene servicios activos",
                    content = @Content(schema = @Schema(implementation = ApiError.class)))
    })
    public ApiResponse<EmployeeResponse> activate(@PathVariable Long id) {
        return ResponseFactory.success("Empleado reactivado exitosamente", employeeService.activate(id));
    }

}
