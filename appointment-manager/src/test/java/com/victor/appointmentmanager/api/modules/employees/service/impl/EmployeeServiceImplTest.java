package com.victor.appointmentmanager.api.modules.employees.service.impl;

import com.victor.appointmentmanager.api.common.exception.BusinessException;
import com.victor.appointmentmanager.api.common.exception.ResourceNotFoundException;
import com.victor.appointmentmanager.api.common.audit.PermanentDeletionAuditLogger;
import com.victor.appointmentmanager.api.common.filter.ActiveFilter;
import com.victor.appointmentmanager.api.modules.schedule.repository.ScheduleRepository;
import com.victor.appointmentmanager.api.modules.appointments.repository.AppointmentRepository;
import com.victor.appointmentmanager.api.modules.employees.dto.request.CreateEmployeeRequest;
import com.victor.appointmentmanager.api.modules.employees.dto.request.UpdateEmployeeRequest;
import com.victor.appointmentmanager.api.modules.employees.dto.response.EmployeeResponse;
import com.victor.appointmentmanager.api.modules.employees.dto.response.EmployeeServiceResponse;
import com.victor.appointmentmanager.api.modules.employees.entity.Employee;
import com.victor.appointmentmanager.api.modules.employees.mapper.EmployeeMapper;
import com.victor.appointmentmanager.api.modules.employees.repository.EmployeeRepository;
import com.victor.appointmentmanager.api.modules.services.entity.Service;
import com.victor.appointmentmanager.api.modules.services.repository.ServiceRepository;
import com.victor.appointmentmanager.api.security.CurrentUserProvider;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EmployeeServiceImplTest {

    @Mock
    private EmployeeRepository employeeRepository;

    @Mock
    private AppointmentRepository appointmentRepository;

    @Mock
    private ScheduleRepository scheduleRepository;

    @Mock
    private PermanentDeletionAuditLogger auditLogger;

    @Mock
    private BusinessRepository businessRepository;

    @Mock
    private ServiceRepository serviceRepository;

    @Mock
    private EmployeeMapper employeeMapper;

    @Mock
    private CurrentUserProvider currentUserProvider;

    @InjectMocks
    private EmployeeServiceImpl employeeService;

    private Business business;
    private Employee employee;
    private Service serviceA;
    private Service serviceB;

    @BeforeEach
    void setUp() {
        business = new Business();
        business.setId(1L);
        business.setName("Barbería Central");

        serviceA = new Service();
        serviceA.setId(4L);
        serviceA.setName("Corte");
        serviceA.setDurationMinutes(30);
        serviceA.setPrice(new BigDecimal("15.00"));
        serviceA.setColor("#3B82F6");
        serviceA.setBusiness(business);
        serviceA.setActive(true);

        serviceB = new Service();
        serviceB.setId(6L);
        serviceB.setName("Barba");
        serviceB.setDurationMinutes(20);
        serviceB.setPrice(new BigDecimal("10.00"));
        serviceB.setColor("#000000");
        serviceB.setBusiness(business);
        serviceB.setActive(true);

        employee = new Employee();
        employee.setId(5L);
        employee.setFirstName("Juan");
        employee.setLastName("Pérez");
        employee.setPhone("0981000000");
        employee.setColor("#3B82F6");
        employee.setBusiness(business);
        employee.setActive(true);

        lenient().when(currentUserProvider.getCurrentBusinessId()).thenReturn(1L);
    }

    private CreateEmployeeRequest buildCreateRequest(Set<Long> serviceIds) {
        CreateEmployeeRequest request = new CreateEmployeeRequest();
        request.setFirstName("Juan");
        request.setLastName("Pérez");
        request.setPhone("0981000000");
        request.setColor("#3B82F6");
        request.setServiceIds(serviceIds);
        return request;
    }

    @Test
    void createsEmployeeSuccessfullyWithOneService() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(employeeRepository.existsByPhoneAndBusinessId("0981000000", 1L)).thenReturn(false);
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeMapper.toEntity(request)).thenReturn(employee);
        when(employeeRepository.save(employee)).thenReturn(employee);

        EmployeeResponse response = new EmployeeResponse();
        response.setId(5L);
        when(employeeMapper.toDto(employee)).thenReturn(response);

        EmployeeResponse result = employeeService.create(request);

        assertThat(result.getId()).isEqualTo(5L);
        assertThat(employee.getBusiness()).isEqualTo(business);
        assertThat(employee.getServices()).containsExactly(serviceA);
        verify(employeeRepository).save(employee);
    }

    @Test
    void createsEmployeeSuccessfullyWithMultipleServices() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L, 6L));

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(employeeRepository.existsByPhoneAndBusinessId("0981000000", 1L)).thenReturn(false);
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L, 6L), 1L))
                .thenReturn(List.of(serviceA, serviceB));
        when(employeeMapper.toEntity(request)).thenReturn(employee);
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.create(request);

        assertThat(employee.getServices()).containsExactlyInAnyOrder(serviceA, serviceB);
    }

    @Test
    void throwsBusinessExceptionWhenPhoneAlreadyExistsInBusinessOnCreate() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(employeeRepository.existsByPhoneAndBusinessId("0981000000", 1L)).thenReturn(true);

        assertThatThrownBy(() -> employeeService.create(request))
                .isInstanceOf(BusinessException.class);

        verify(employeeRepository, never()).save(any());
        verify(serviceRepository, never()).findAllByIdInAndBusinessIdAndActiveTrue(any(), any());
    }

    @Test
    void throwsResourceNotFoundWhenServiceDoesNotExistOnCreate() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L, 999L));

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(employeeRepository.existsByPhoneAndBusinessId("0981000000", 1L)).thenReturn(false);
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L, 999L), 1L))
                .thenReturn(List.of(serviceA));

        assertThatThrownBy(() -> employeeService.create(request))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(employeeRepository, never()).save(any());
    }

    @Test
    void throwsResourceNotFoundWhenServiceIsInactiveOnCreate() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(employeeRepository.existsByPhoneAndBusinessId("0981000000", 1L)).thenReturn(false);
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of());

        assertThatThrownBy(() -> employeeService.create(request))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(employeeRepository, never()).save(any());
    }

    @Test
    void throwsResourceNotFoundWhenServiceBelongsToAnotherBusinessOnCreate() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(employeeRepository.existsByPhoneAndBusinessId("0981000000", 1L)).thenReturn(false);
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of());

        assertThatThrownBy(() -> employeeService.create(request))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(employeeRepository, never()).save(any());
    }

    @Test
    void employeeResponseIncludesServices() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(employeeRepository.existsByPhoneAndBusinessId("0981000000", 1L)).thenReturn(false);
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeMapper.toEntity(request)).thenReturn(employee);
        when(employeeRepository.save(employee)).thenReturn(employee);

        EmployeeServiceResponse serviceResponse = new EmployeeServiceResponse();
        serviceResponse.setId(4L);
        serviceResponse.setName("Corte");
        EmployeeResponse response = new EmployeeResponse();
        response.setServices(Set.of(serviceResponse));
        when(employeeMapper.toDto(employee)).thenReturn(response);

        EmployeeResponse result = employeeService.create(request);

        assertThat(result.getServices()).extracting(EmployeeServiceResponse::getName).containsExactly("Corte");
    }

    @Test
    void updatesEmployeeSuccessfully() {
        UpdateEmployeeRequest request = new UpdateEmployeeRequest();
        request.setFirstName("Juan Carlos");
        request.setLastName("Pérez");
        request.setPhone("0981000000");
        request.setColor("#000000");
        request.setServiceIds(Set.of(4L));

        when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(5L, 1L)).thenReturn(Optional.of(employee));
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeRepository.save(employee)).thenReturn(employee);

        EmployeeResponse response = new EmployeeResponse();
        response.setFirstName("Juan Carlos");
        when(employeeMapper.toDto(employee)).thenReturn(response);

        EmployeeResponse result = employeeService.update(5L, request);

        assertThat(result.getFirstName()).isEqualTo("Juan Carlos");
        verify(employeeMapper).updateEntityFromRequest(request, employee);
        verify(employeeRepository, never()).existsByPhoneAndBusinessId(any(), any());
    }

    @Test
    void updateReplacesPreviousServicesCompletely() {
        employee.setServices(new java.util.HashSet<>(Set.of(serviceB)));

        UpdateEmployeeRequest request = new UpdateEmployeeRequest();
        request.setFirstName("Juan");
        request.setLastName("Pérez");
        request.setPhone("0981000000");
        request.setColor("#3B82F6");
        request.setServiceIds(Set.of(4L));

        when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(5L, 1L)).thenReturn(Optional.of(employee));
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.update(5L, request);

        assertThat(employee.getServices()).containsExactly(serviceA);
        assertThat(employee.getServices()).doesNotContain(serviceB);
    }

    @Test
    void throwsResourceNotFoundWhenUpdatingWithServiceFromAnotherBusiness() {
        UpdateEmployeeRequest request = new UpdateEmployeeRequest();
        request.setFirstName("Juan");
        request.setLastName("Pérez");
        request.setPhone("0981000000");
        request.setColor("#3B82F6");
        request.setServiceIds(Set.of(999L));

        when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(5L, 1L)).thenReturn(Optional.of(employee));
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(999L), 1L))
                .thenReturn(List.of());

        assertThatThrownBy(() -> employeeService.update(5L, request))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(employeeRepository, never()).save(any());
    }

    @Test
    void throwsResourceNotFoundWhenUpdatingEmployeeOfAnotherBusiness() {
        UpdateEmployeeRequest request = new UpdateEmployeeRequest();
        request.setFirstName("Juan Carlos");
        request.setLastName("Pérez");
        request.setPhone("0981000000");
        request.setColor("#000000");
        request.setServiceIds(Set.of(4L));

        when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(5L, 1L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> employeeService.update(5L, request))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(employeeRepository, never()).save(any());
    }

    @Test
    void throwsResourceNotFoundWhenFindingEmployeeOfAnotherBusiness() {
        when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(5L, 1L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> employeeService.findById(5L))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void findByIdReturnsEmployeeWithServices() {
        EmployeeServiceResponse serviceResponse = new EmployeeServiceResponse();
        serviceResponse.setId(4L);
        serviceResponse.setName("Corte");
        EmployeeResponse response = new EmployeeResponse();
        response.setId(5L);
        response.setServices(Set.of(serviceResponse));

        when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(5L, 1L)).thenReturn(Optional.of(employee));
        when(employeeMapper.toDto(employee)).thenReturn(response);

        EmployeeResponse result = employeeService.findById(5L);

        assertThat(result.getServices()).extracting(EmployeeServiceResponse::getName).containsExactly("Corte");
    }

    @Test
    void softDeletesEmployee() {
        when(employeeRepository.findByIdAndBusinessId(5L, 1L)).thenReturn(Optional.of(employee));
        when(appointmentRepository.existsByBusinessIdAndEmployeeIdAndStatusInAndEndAtGreaterThan(
                eq(1L), eq(5L), any(), any(Instant.class))).thenReturn(false);
        when(employeeRepository.save(employee)).thenReturn(employee);

        employeeService.delete(5L);

        assertThat(employee.getActive()).isFalse();
        verify(employeeRepository).save(employee);
    }

    @Test
    void throwsResourceNotFoundWhenDeletingEmployeeOfAnotherBusiness() {
        when(employeeRepository.findByIdAndBusinessId(5L, 1L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> employeeService.delete(5L))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(employeeRepository, never()).save(any());
    }

    @Test
    void throwsBusinessExceptionWhenDeletingAlreadyInactiveEmployee() {
        employee.setActive(false);
        when(employeeRepository.findByIdAndBusinessId(5L, 1L)).thenReturn(Optional.of(employee));

        assertThatThrownBy(() -> employeeService.delete(5L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("ya está inactivo");

        verify(employeeRepository, never()).save(any());
    }

    @Test
    void blocksDeactivationWhenEmployeeHasFuturePendingAppointments() {
        when(employeeRepository.findByIdAndBusinessId(5L, 1L)).thenReturn(Optional.of(employee));
        when(appointmentRepository.existsByBusinessIdAndEmployeeIdAndStatusInAndEndAtGreaterThan(
                eq(1L), eq(5L), any(), any(Instant.class))).thenReturn(true);

        assertThatThrownBy(() -> employeeService.delete(5L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("citas futuras");

        assertThat(employee.getActive()).isTrue();
        verify(employeeRepository, never()).save(any());
    }

    @Test
    void activatesInactiveEmployeeKeepingActiveServices() {
        employee.setActive(false);
        employee.setServices(new java.util.HashSet<>(Set.of(serviceA)));
        when(employeeRepository.findByIdAndBusinessId(5L, 1L)).thenReturn(Optional.of(employee));
        when(employeeRepository.save(employee)).thenReturn(employee);
        EmployeeResponse response = new EmployeeResponse();
        response.setId(5L);
        when(employeeMapper.toDto(employee)).thenReturn(response);

        EmployeeResponse result = employeeService.activate(5L);

        assertThat(employee.getActive()).isTrue();
        assertThat(employee.getServices()).containsExactly(serviceA);
        assertThat(result.getId()).isEqualTo(5L);
    }

    @Test
    void activationDropsInactiveServicesFromTheAssignment() {
        serviceB.setActive(false);
        employee.setActive(false);
        employee.setServices(new java.util.HashSet<>(Set.of(serviceA, serviceB)));
        when(employeeRepository.findByIdAndBusinessId(5L, 1L)).thenReturn(Optional.of(employee));
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.activate(5L);

        assertThat(employee.getServices()).containsExactly(serviceA);
    }

    @Test
    void rejectsActivationWhenNoAssignedServiceIsActive() {
        serviceA.setActive(false);
        employee.setActive(false);
        employee.setServices(new java.util.HashSet<>(Set.of(serviceA)));
        when(employeeRepository.findByIdAndBusinessId(5L, 1L)).thenReturn(Optional.of(employee));

        assertThatThrownBy(() -> employeeService.activate(5L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("servicios activos");

        assertThat(employee.getActive()).isFalse();
        verify(employeeRepository, never()).save(any());
    }

    @Test
    void throwsBusinessExceptionWhenActivatingAlreadyActiveEmployee() {
        when(employeeRepository.findByIdAndBusinessId(5L, 1L)).thenReturn(Optional.of(employee));

        assertThatThrownBy(() -> employeeService.activate(5L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("ya está activo");

        verify(employeeRepository, never()).save(any());
    }

    @Test
    void throwsResourceNotFoundWhenActivatingEmployeeOfAnotherBusiness() {
        when(employeeRepository.findByIdAndBusinessId(5L, 1L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> employeeService.activate(5L))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(employeeRepository, never()).save(any());
    }

    @Test
    void permanentlyDeletesInactiveEmployeeRemovingSchedulesFirstInTheSameTransaction() {
        employee.setActive(false);
        when(employeeRepository.findByIdAndBusinessIdForUpdate(5L, 1L)).thenReturn(Optional.of(employee));
        when(appointmentRepository.existsByBusinessIdAndEmployeeId(1L, 5L)).thenReturn(false);

        employeeService.deletePermanently(5L);

        InOrder order = inOrder(scheduleRepository, employeeRepository, auditLogger);
        order.verify(scheduleRepository).deleteAllByEmployeeId(5L);
        order.verify(employeeRepository).delete(employee);
        order.verify(employeeRepository).flush();
        order.verify(auditLogger).recordAfterCommit("EMPLOYEE", 5L, 1L);
        verify(serviceRepository, never()).delete(any());
    }

    @Test
    void permanentDeleteRejectsActiveEmployee() {
        when(employeeRepository.findByIdAndBusinessIdForUpdate(5L, 1L)).thenReturn(Optional.of(employee));

        assertThatThrownBy(() -> employeeService.deletePermanently(5L))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Primero debe desactivar el empleado antes de eliminarlo definitivamente.");

        verify(scheduleRepository, never()).deleteAllByEmployeeId(any());
        verify(employeeRepository, never()).delete(any());
    }

    @Test
    void permanentDeleteRejectsEmployeeWithAppointmentsAndKeepsSchedules() {
        employee.setActive(false);
        when(employeeRepository.findByIdAndBusinessIdForUpdate(5L, 1L)).thenReturn(Optional.of(employee));
        when(appointmentRepository.existsByBusinessIdAndEmployeeId(1L, 5L)).thenReturn(true);

        assertThatThrownBy(() -> employeeService.deletePermanently(5L))
                .isInstanceOf(BusinessException.class)
                .hasMessage("No se puede eliminar definitivamente el empleado porque tiene citas asociadas.");

        verify(scheduleRepository, never()).deleteAllByEmployeeId(any());
        verify(employeeRepository, never()).delete(any());
    }

    @Test
    void permanentDeleteReturnsNotFoundForEmployeeOfAnotherBusiness() {
        when(employeeRepository.findByIdAndBusinessIdForUpdate(5L, 1L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> employeeService.deletePermanently(5L))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(scheduleRepository, never()).deleteAllByEmployeeId(any());
    }

    @Test
    void permanentDeleteTranslatesIntegrityViolationIntoBusinessException() {
        employee.setActive(false);
        when(employeeRepository.findByIdAndBusinessIdForUpdate(5L, 1L)).thenReturn(Optional.of(employee));
        doThrow(new DataIntegrityViolationException("fk_violation")).when(employeeRepository).flush();

        assertThatThrownBy(() -> employeeService.deletePermanently(5L))
                .isInstanceOf(BusinessException.class)
                .hasMessageNotContaining("fk_violation");

        verify(auditLogger, never()).recordAfterCommit(any(), any(), any());
    }

    @Test
    void listsOnlyActiveEmployeesForActiveFilter() {
        Pageable pageable = PageRequest.of(0, 10);
        when(employeeRepository.findByBusinessIdAndFirstNameContainingIgnoreCaseAndActiveTrue(1L, "", pageable))
                .thenReturn(new PageImpl<>(List.of(employee)));
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        assertThat(employeeService.findAll(null, ActiveFilter.ACTIVE, pageable).getContent()).hasSize(1);

        verify(employeeRepository, never()).findByBusinessIdAndFirstNameContainingIgnoreCase(any(), any(), any());
    }

    @Test
    void listsOnlyInactiveEmployeesForInactiveFilter() {
        Pageable pageable = PageRequest.of(0, 10);
        when(employeeRepository.findByBusinessIdAndFirstNameContainingIgnoreCaseAndActiveFalse(1L, "ju", pageable))
                .thenReturn(new PageImpl<>(List.of(employee)));
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        assertThat(employeeService.findAll("ju", ActiveFilter.INACTIVE, pageable).getContent()).hasSize(1);
    }

    @Test
    void listsActiveAndInactiveEmployeesForAllFilter() {
        Pageable pageable = PageRequest.of(0, 10);
        when(employeeRepository.findByBusinessIdAndFirstNameContainingIgnoreCase(1L, "", pageable))
                .thenReturn(new PageImpl<>(List.of(employee)));
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        assertThat(employeeService.findAll(null, ActiveFilter.ALL, pageable).getContent()).hasSize(1);
    }

    @Test
    void createsEmployeeWithPhoneAndEmail() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));
        request.setEmail("juan@example.com");

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(employeeRepository.existsByPhoneAndBusinessId("0981000000", 1L)).thenReturn(false);
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeMapper.toEntity(request)).thenReturn(employee);
        when(employeeRepository.save(employee)).thenReturn(employee);

        EmployeeResponse response = new EmployeeResponse();
        response.setPhone("0981000000");
        response.setEmail("juan@example.com");
        when(employeeMapper.toDto(employee)).thenReturn(response);

        EmployeeResponse result = employeeService.create(request);

        assertThat(result.getPhone()).isEqualTo("0981000000");
        assertThat(result.getEmail()).isEqualTo("juan@example.com");
    }

    @Test
    void createsEmployeeWithoutPhone() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));
        request.setPhone(null);

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeMapper.toEntity(request)).thenReturn(employee);
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.create(request);

        verify(employeeRepository, never()).existsByPhoneAndBusinessId(any(), any());
        verify(employeeRepository).save(employee);
    }

    @Test
    void createsEmployeeWithoutEmail() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));
        request.setEmail(null);

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(employeeRepository.existsByPhoneAndBusinessId("0981000000", 1L)).thenReturn(false);
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeMapper.toEntity(request)).thenReturn(employee);
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.create(request);

        verify(employeeRepository).save(employee);
    }

    @Test
    void createsEmployeeWithoutPhoneAndEmail() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));
        request.setPhone(null);
        request.setEmail(null);

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeMapper.toEntity(request)).thenReturn(employee);
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.create(request);

        verify(employeeRepository, never()).existsByPhoneAndBusinessId(any(), any());
        verify(employeeRepository).save(employee);
    }

    @Test
    void emptyPhoneIsNormalizedToNullOnCreateRequest() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));
        request.setPhone("");

        assertThat(request.getPhone()).isNull();
    }

    @Test
    void emptyEmailIsNormalizedToNullOnCreateRequest() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));
        request.setEmail("");

        assertThat(request.getEmail()).isNull();
    }

    @Test
    void whitespaceOnlyPhoneAndEmailAreNormalizedToNullOnCreateRequest() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));
        request.setPhone("   ");
        request.setEmail("   ");

        assertThat(request.getPhone()).isNull();
        assertThat(request.getEmail()).isNull();
    }

    @Test
    void whitespaceOnlyPhoneAndEmailAreNormalizedToNullOnUpdateRequest() {
        UpdateEmployeeRequest request = new UpdateEmployeeRequest();
        request.setPhone("   ");
        request.setEmail("   ");

        assertThat(request.getPhone()).isNull();
        assertThat(request.getEmail()).isNull();
    }

    @Test
    void duplicatePhoneIsOnlyValidatedWhenPhoneHasValue() {
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));
        request.setPhone(null);

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeMapper.toEntity(request)).thenReturn(employee);
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.create(request);

        verify(employeeRepository, never()).existsByPhoneAndBusinessId(any(), any());
    }

    @Test
    void twoEmployeesWithNullPhoneAreAllowed() {
        CreateEmployeeRequest firstRequest = buildCreateRequest(Set.of(4L));
        firstRequest.setPhone(null);

        when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeMapper.toEntity(firstRequest)).thenReturn(employee);
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.create(firstRequest);

        Employee secondEmployee = new Employee();
        secondEmployee.setId(9L);
        secondEmployee.setBusiness(business);
        CreateEmployeeRequest secondRequest = buildCreateRequest(Set.of(4L));
        secondRequest.setPhone(null);
        when(employeeMapper.toEntity(secondRequest)).thenReturn(secondEmployee);
        when(employeeRepository.save(secondEmployee)).thenReturn(secondEmployee);
        when(employeeMapper.toDto(secondEmployee)).thenReturn(new EmployeeResponse());

        employeeService.create(secondRequest);

        verify(employeeRepository, never()).existsByPhoneAndBusinessId(any(), any());
        verify(employeeRepository).save(employee);
        verify(employeeRepository).save(secondEmployee);
    }

    @Test
    void updateRemovesExistingPhoneWhenSetToNull() {
        UpdateEmployeeRequest request = new UpdateEmployeeRequest();
        request.setFirstName("Juan");
        request.setLastName("Pérez");
        request.setPhone(null);
        request.setColor("#3B82F6");
        request.setServiceIds(Set.of(4L));

        when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(5L, 1L)).thenReturn(Optional.of(employee));
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.update(5L, request);

        verify(employeeMapper).updateEntityFromRequest(request, employee);
        verify(employeeRepository, never()).existsByPhoneAndBusinessId(any(), any());
    }

    @Test
    void updateRemovesExistingEmailWhenSetToNull() {
        employee.setEmail("juan@example.com");

        UpdateEmployeeRequest request = new UpdateEmployeeRequest();
        request.setFirstName("Juan");
        request.setLastName("Pérez");
        request.setPhone("0981000000");
        request.setEmail(null);
        request.setColor("#3B82F6");
        request.setServiceIds(Set.of(4L));

        when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(5L, 1L)).thenReturn(Optional.of(employee));
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.update(5L, request);

        verify(employeeMapper).updateEntityFromRequest(request, employee);
    }

    @Test
    void updateAddsPhoneThatWasPreviouslyNull() {
        employee.setPhone(null);

        UpdateEmployeeRequest request = new UpdateEmployeeRequest();
        request.setFirstName("Juan");
        request.setLastName("Pérez");
        request.setPhone("0987654321");
        request.setColor("#3B82F6");
        request.setServiceIds(Set.of(4L));

        when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(5L, 1L)).thenReturn(Optional.of(employee));
        when(employeeRepository.existsByPhoneAndBusinessId("0987654321", 1L)).thenReturn(false);
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.update(5L, request);

        verify(employeeRepository).existsByPhoneAndBusinessId("0987654321", 1L);
        verify(employeeRepository).save(employee);
    }

    @Test
    void updateAddsEmailThatWasPreviouslyNull() {
        UpdateEmployeeRequest request = new UpdateEmployeeRequest();
        request.setFirstName("Juan");
        request.setLastName("Pérez");
        request.setPhone("0981000000");
        request.setEmail("juan@example.com");
        request.setColor("#3B82F6");
        request.setServiceIds(Set.of(4L));

        when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(5L, 1L)).thenReturn(Optional.of(employee));
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 1L))
                .thenReturn(List.of(serviceA));
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.update(5L, request);

        verify(employeeMapper).updateEntityFromRequest(request, employee);
        verify(employeeRepository).save(employee);
    }

    @Test
    void throwsBusinessExceptionWhenUpdatingPhoneToAnAlreadyUsedOne() {
        UpdateEmployeeRequest request = new UpdateEmployeeRequest();
        request.setFirstName("Juan");
        request.setLastName("Pérez");
        request.setPhone("0987654321");
        request.setColor("#3B82F6");
        request.setServiceIds(Set.of(4L));

        when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(5L, 1L)).thenReturn(Optional.of(employee));
        when(employeeRepository.existsByPhoneAndBusinessId("0987654321", 1L)).thenReturn(true);

        assertThatThrownBy(() -> employeeService.update(5L, request))
                .isInstanceOf(BusinessException.class);

        verify(employeeRepository, never()).save(any());
    }

    @Test
    void checksPhoneUniquenessScopedToAuthenticatedBusinessOnly() {
        when(currentUserProvider.getCurrentBusinessId()).thenReturn(2L);
        CreateEmployeeRequest request = buildCreateRequest(Set.of(4L));

        Business otherBusiness = new Business();
        otherBusiness.setId(2L);
        when(businessRepository.findByIdAndActiveTrue(2L)).thenReturn(Optional.of(otherBusiness));
        when(employeeRepository.existsByPhoneAndBusinessId("0981000000", 2L)).thenReturn(false);
        when(serviceRepository.findAllByIdInAndBusinessIdAndActiveTrue(Set.of(4L), 2L))
                .thenReturn(List.of(serviceA));
        when(employeeMapper.toEntity(request)).thenReturn(employee);
        when(employeeRepository.save(employee)).thenReturn(employee);
        when(employeeMapper.toDto(employee)).thenReturn(new EmployeeResponse());

        employeeService.create(request);

        verify(employeeRepository).existsByPhoneAndBusinessId("0981000000", 2L);
        verify(employeeRepository, never()).existsByPhoneAndBusinessId("0981000000", 1L);
    }

}
