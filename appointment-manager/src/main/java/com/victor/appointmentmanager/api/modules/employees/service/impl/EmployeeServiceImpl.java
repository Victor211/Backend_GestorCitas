package com.victor.appointmentmanager.api.modules.employees.service.impl;

import com.victor.appointmentmanager.api.common.exception.BusinessException;
import com.victor.appointmentmanager.api.common.exception.ResourceNotFoundException;
import com.victor.appointmentmanager.api.common.audit.PermanentDeletionAuditLogger;
import com.victor.appointmentmanager.api.common.filter.ActiveFilter;
import com.victor.appointmentmanager.api.modules.schedule.repository.ScheduleRepository;
import com.victor.appointmentmanager.api.modules.appointments.enums.AppointmentStatus;
import com.victor.appointmentmanager.api.modules.appointments.repository.AppointmentRepository;
import com.victor.appointmentmanager.api.modules.employees.dto.request.CreateEmployeeRequest;
import com.victor.appointmentmanager.api.modules.employees.dto.request.UpdateEmployeeRequest;
import com.victor.appointmentmanager.api.modules.employees.dto.response.EmployeeResponse;
import com.victor.appointmentmanager.api.modules.employees.entity.Employee;
import com.victor.appointmentmanager.api.modules.employees.mapper.EmployeeMapper;
import com.victor.appointmentmanager.api.modules.employees.repository.EmployeeRepository;
import com.victor.appointmentmanager.api.modules.employees.service.EmployeeService;
import com.victor.appointmentmanager.api.modules.services.entity.Service;
import com.victor.appointmentmanager.api.modules.services.repository.ServiceRepository;
import com.victor.appointmentmanager.api.security.CurrentUserProvider;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@org.springframework.stereotype.Service
@RequiredArgsConstructor
public class EmployeeServiceImpl implements EmployeeService {

    private static final List<AppointmentStatus> PENDING_STATUSES =
            List.of(AppointmentStatus.PENDING, AppointmentStatus.CONFIRMED);

    private final EmployeeRepository employeeRepository;
    private final AppointmentRepository appointmentRepository;
    private final ScheduleRepository scheduleRepository;
    private final PermanentDeletionAuditLogger auditLogger;
    private final BusinessRepository businessRepository;
    private final ServiceRepository serviceRepository;
    private final EmployeeMapper employeeMapper;
    private final CurrentUserProvider currentUserProvider;

    @Override
    @Transactional
    public EmployeeResponse create(CreateEmployeeRequest request) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        Business business = findActiveBusinessOrThrow(businessId);
        assertPhoneIsAvailable(request.getPhone(), businessId);
        Set<Service> services = findOwnedServicesOrThrow(request.getServiceIds(), businessId);

        Employee employee = employeeMapper.toEntity(request);
        employee.setBusiness(business);
        employee.setServices(services);

        Employee saved = employeeRepository.save(employee);
        return employeeMapper.toDto(saved);
    }

    @Override
    @Transactional
    public EmployeeResponse update(Long id, UpdateEmployeeRequest request) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        Employee employee = findOwnedByIdOrThrow(id, businessId);

        if (!Objects.equals(employee.getPhone(), request.getPhone())) {
            assertPhoneIsAvailable(request.getPhone(), businessId);
        }

        Set<Service> services = findOwnedServicesOrThrow(request.getServiceIds(), businessId);

        employeeMapper.updateEntityFromRequest(request, employee);
        employee.setServices(services);

        Employee updated = employeeRepository.save(employee);
        return employeeMapper.toDto(updated);
    }

    @Override
    @Transactional(readOnly = true)
    public EmployeeResponse findById(Long id) {
        return employeeMapper.toDto(findOwnedByIdOrThrow(id, currentUserProvider.getCurrentBusinessId()));
    }

    @Override
    @Transactional(readOnly = true)
    public Page<EmployeeResponse> findAll(String firstName, ActiveFilter filter, Pageable pageable) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        String searchTerm = firstName != null ? firstName : "";
        Page<Employee> page = switch (filter) {
            case ACTIVE -> employeeRepository.findByBusinessIdAndFirstNameContainingIgnoreCaseAndActiveTrue(
                    businessId, searchTerm, pageable);
            case INACTIVE -> employeeRepository.findByBusinessIdAndFirstNameContainingIgnoreCaseAndActiveFalse(
                    businessId, searchTerm, pageable);
            case ALL -> employeeRepository.findByBusinessIdAndFirstNameContainingIgnoreCase(
                    businessId, searchTerm, pageable);
        };
        return page.map(employeeMapper::toDto);
    }

    @Override
    @Transactional
    public void delete(Long id) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        Employee employee = findAnyStateByIdOrThrow(id, businessId);
        if (!Boolean.TRUE.equals(employee.getActive())) {
            throw new BusinessException("El empleado ya está inactivo");
        }
        if (appointmentRepository.existsByBusinessIdAndEmployeeIdAndStatusInAndEndAtGreaterThan(
                businessId, id, PENDING_STATUSES, Instant.now())) {
            throw new BusinessException(
                    "No se puede desactivar el empleado porque tiene citas futuras pendientes");
        }
        employee.setActive(false);
        employeeRepository.save(employee);
    }

    /**
     * Reactiva al empleado conservando su id, horarios y citas históricas. Los servicios inactivos que
     * aún tuviera asignados se quitan de la asignación para que no queden ofrecibles; si no le queda
     * ningún servicio activo se rechaza, porque quedaría activo pero sin poder atender nada.
     */
    @Override
    @Transactional
    public EmployeeResponse activate(Long id) {
        Employee employee = findAnyStateByIdOrThrow(id, currentUserProvider.getCurrentBusinessId());
        if (Boolean.TRUE.equals(employee.getActive())) {
            throw new BusinessException("El empleado ya está activo");
        }
        Set<Service> activeServices = new HashSet<>();
        for (Service assigned : employee.getServices()) {
            if (Boolean.TRUE.equals(assigned.getActive())) {
                activeServices.add(assigned);
            }
        }
        if (activeServices.isEmpty()) {
            throw new BusinessException("No se puede reactivar el empleado porque no tiene servicios activos "
                    + "asignados; reactive algún servicio o asigne uno nuevo");
        }
        employee.setServices(activeServices);
        employee.setActive(true);
        return employeeMapper.toDto(employeeRepository.save(employee));
    }

    /**
     * Eliminación física. Solo procede con el empleado inactivo y sin citas de ningún estado. En una única
     * transacción borra sus horarios (activos e inactivos) y, al borrar al empleado, sus filas de
     * {@code employee_services} (lado dueño de la relación); los servicios no se tocan. Cualquier fallo
     * revierte todo, incluidos los horarios.
     */
    @Override
    @Transactional
    public void deletePermanently(Long id) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        Employee employee = employeeRepository.findByIdAndBusinessIdForUpdate(id, businessId)
                .orElseThrow(() -> new ResourceNotFoundException("Empleado no encontrado con id " + id));

        if (Boolean.TRUE.equals(employee.getActive())) {
            throw new BusinessException("Primero debe desactivar el empleado antes de eliminarlo definitivamente.");
        }
        if (appointmentRepository.existsByBusinessIdAndEmployeeId(businessId, id)) {
            throw new BusinessException(
                    "No se puede eliminar definitivamente el empleado porque tiene citas asociadas.");
        }

        try {
            scheduleRepository.deleteAllByEmployeeId(id);
            employeeRepository.delete(employee);
            employeeRepository.flush();
        } catch (DataIntegrityViolationException ex) {
            throw new BusinessException("No se puede eliminar definitivamente el empleado porque fue vinculado a "
                    + "otros registros mientras se procesaba la solicitud. Intente nuevamente.");
        }
        auditLogger.recordAfterCommit("EMPLOYEE", id, businessId);
    }

    private Employee findAnyStateByIdOrThrow(Long id, Long businessId) {
        return employeeRepository.findByIdAndBusinessId(id, businessId)
                .orElseThrow(() -> new ResourceNotFoundException("Empleado no encontrado con id " + id));
    }

    private Employee findOwnedByIdOrThrow(Long id, Long businessId) {
        return employeeRepository.findByIdAndBusinessIdAndActiveTrue(id, businessId)
                .orElseThrow(() -> new ResourceNotFoundException("Empleado no encontrado con id " + id));
    }

    private Business findActiveBusinessOrThrow(Long businessId) {
        return businessRepository.findByIdAndActiveTrue(businessId)
                .orElseThrow(() -> new ResourceNotFoundException("Negocio no encontrado con id " + businessId));
    }

    private void assertPhoneIsAvailable(String phone, Long businessId) {
        if (phone == null) {
            return;
        }
        if (employeeRepository.existsByPhoneAndBusinessId(phone, businessId)) {
            throw new BusinessException("Ya existe un empleado con el teléfono '" + phone + "'");
        }
    }

    private Set<Service> findOwnedServicesOrThrow(Set<Long> serviceIds, Long businessId) {
        List<Service> services = serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(serviceIds, businessId);
        if (services.size() != serviceIds.size()) {
            throw new ResourceNotFoundException(
                    "Uno o más servicios no existen, no están activos o no pertenecen a este negocio");
        }
        return new HashSet<>(services);
    }

}
