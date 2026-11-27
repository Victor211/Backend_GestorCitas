package com.victor.appointmentmanager.api.modules.services.service.impl;

import com.victor.appointmentmanager.api.common.exception.BusinessException;
import com.victor.appointmentmanager.api.common.exception.ResourceNotFoundException;
import com.victor.appointmentmanager.api.common.audit.PermanentDeletionAuditLogger;
import com.victor.appointmentmanager.api.common.filter.ActiveFilter;
import com.victor.appointmentmanager.api.modules.employees.repository.EmployeeRepository;
import com.victor.appointmentmanager.api.modules.appointments.enums.AppointmentStatus;
import com.victor.appointmentmanager.api.modules.appointments.repository.AppointmentRepository;
import com.victor.appointmentmanager.api.modules.services.dto.request.CreateServiceRequest;
import com.victor.appointmentmanager.api.modules.services.dto.request.UpdateServiceRequest;
import com.victor.appointmentmanager.api.modules.services.dto.response.ServiceResponse;
import com.victor.appointmentmanager.api.modules.services.entity.Service;
import com.victor.appointmentmanager.api.modules.services.mapper.ServiceMapper;
import com.victor.appointmentmanager.api.modules.services.repository.ServiceRepository;
import com.victor.appointmentmanager.api.modules.services.service.ServiceService;
import com.victor.appointmentmanager.api.security.CurrentUserProvider;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@org.springframework.stereotype.Service
@RequiredArgsConstructor
public class ServiceServiceImpl implements ServiceService {

    private static final List<AppointmentStatus> PENDING_STATUSES =
            List.of(AppointmentStatus.PENDING, AppointmentStatus.CONFIRMED);

    private final ServiceRepository serviceRepository;
    private final AppointmentRepository appointmentRepository;
    private final EmployeeRepository employeeRepository;
    private final PermanentDeletionAuditLogger auditLogger;
    private final BusinessRepository businessRepository;
    private final ServiceMapper serviceMapper;
    private final CurrentUserProvider currentUserProvider;

    @Override
    @Transactional
    public ServiceResponse create(CreateServiceRequest request) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        Business business = findActiveBusinessOrThrow(businessId);
        assertNameIsAvailable(request.getName(), businessId);

        Service service = serviceMapper.toEntity(request);
        service.setBusiness(business);

        Service saved = serviceRepository.save(service);
        return serviceMapper.toDto(saved);
    }

    @Override
    @Transactional
    public ServiceResponse update(Long id, UpdateServiceRequest request) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        Service service = findOwnedByIdOrThrow(id, businessId);

        if (!service.getName().equalsIgnoreCase(request.getName())) {
            assertNameIsAvailable(request.getName(), businessId);
        }

        serviceMapper.updateEntityFromRequest(request, service);

        Service updated = serviceRepository.save(service);
        return serviceMapper.toDto(updated);
    }

    @Override
    @Transactional(readOnly = true)
    public ServiceResponse findById(Long id) {
        return serviceMapper.toDto(findOwnedByIdOrThrow(id, currentUserProvider.getCurrentBusinessId()));
    }

    @Override
    @Transactional(readOnly = true)
    public Page<ServiceResponse> findAll(String name, ActiveFilter filter, Pageable pageable) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        String searchTerm = name != null ? name : "";
        Page<Service> page = switch (filter) {
            case ACTIVE -> serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                    businessId, searchTerm, pageable);
            case INACTIVE -> serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveFalse(
                    businessId, searchTerm, pageable);
            case ALL -> serviceRepository.findByBusinessIdAndNameContainingIgnoreCase(
                    businessId, searchTerm, pageable);
        };
        return page.map(serviceMapper::toDto);
    }

    @Override
    @Transactional
    public void delete(Long id) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        Service service = findAnyStateByIdOrThrow(id, businessId);
        if (!Boolean.TRUE.equals(service.getActive())) {
            throw new BusinessException("El servicio ya está inactivo");
        }
        if (appointmentRepository.existsByBusinessIdAndServiceIdAndStatusInAndEndAtGreaterThan(
                businessId, id, PENDING_STATUSES, Instant.now())) {
            throw new BusinessException(
                    "No se puede desactivar el servicio porque tiene citas futuras pendientes");
        }
        service.setActive(false);
        serviceRepository.save(service);
    }

    @Override
    @Transactional
    public ServiceResponse activate(Long id) {
        Service service = findAnyStateByIdOrThrow(id, currentUserProvider.getCurrentBusinessId());
        if (Boolean.TRUE.equals(service.getActive())) {
            throw new BusinessException("El servicio ya está activo");
        }
        service.setActive(true);
        return serviceMapper.toDto(serviceRepository.save(service));
    }

    /**
     * Eliminación física. Solo procede con el servicio inactivo, sin citas (de cualquier estado) y sin
     * empleados vinculados (activos o inactivos). No desvincula ni borra nada más. La fila se bloquea para
     * serializar frente a altas concurrentes de citas o asignaciones; el FK real es la última barrera.
     */
    @Override
    @Transactional
    public void deletePermanently(Long id) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        Service service = serviceRepository.findByIdAndBusinessIdForUpdate(id, businessId)
                .orElseThrow(() -> new ResourceNotFoundException("Servicio no encontrado con id " + id));

        if (Boolean.TRUE.equals(service.getActive())) {
            throw new BusinessException("Primero debe desactivar el servicio antes de eliminarlo definitivamente.");
        }
        if (appointmentRepository.existsByBusinessIdAndServiceId(businessId, id)) {
            throw new BusinessException(
                    "No se puede eliminar definitivamente el servicio porque tiene citas asociadas.");
        }
        if (employeeRepository.existsByBusinessIdAndAssignedServiceId(businessId, id)) {
            throw new BusinessException("No se puede eliminar definitivamente el servicio porque está vinculado "
                    + "a uno o más empleados.");
        }

        try {
            serviceRepository.delete(service);
            serviceRepository.flush();
        } catch (DataIntegrityViolationException ex) {
            throw new BusinessException("No se puede eliminar definitivamente el servicio porque fue vinculado a "
                    + "otros registros mientras se procesaba la solicitud. Intente nuevamente.");
        }
        auditLogger.recordAfterCommit("SERVICE", id, businessId);
    }

    private Service findAnyStateByIdOrThrow(Long id, Long businessId) {
        return serviceRepository.findByIdAndBusinessId(id, businessId)
                .orElseThrow(() -> new ResourceNotFoundException("Servicio no encontrado con id " + id));
    }

    private Service findOwnedByIdOrThrow(Long id, Long businessId) {
        return serviceRepository.findByIdAndBusinessIdAndActiveTrue(id, businessId)
                .orElseThrow(() -> new ResourceNotFoundException("Servicio no encontrado con id " + id));
    }

    private Business findActiveBusinessOrThrow(Long businessId) {
        return businessRepository.findByIdAndActiveTrue(businessId)
                .orElseThrow(() -> new ResourceNotFoundException("Negocio no encontrado con id " + businessId));
    }

    private void assertNameIsAvailable(String name, Long businessId) {
        if (serviceRepository.existsByNameIgnoreCaseAndBusinessId(name, businessId)) {
            throw new BusinessException("Ya existe un servicio con el nombre '" + name + "'");
        }
    }

}
