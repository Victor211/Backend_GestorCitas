package com.victor.appointmentmanager.api.modules.customers.service.impl;

import com.victor.appointmentmanager.api.common.exception.BusinessException;
import com.victor.appointmentmanager.api.common.exception.ResourceNotFoundException;
import com.victor.appointmentmanager.api.common.audit.PermanentDeletionAuditLogger;
import com.victor.appointmentmanager.api.common.util.PhoneNumbers;
import com.victor.appointmentmanager.api.modules.ai.repository.ConversationStateRepository;
import com.victor.appointmentmanager.api.modules.appointments.repository.AppointmentRepository;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationMessageRepository;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationRepository;
import com.victor.appointmentmanager.api.modules.customers.dto.request.CreateCustomerRequest;
import com.victor.appointmentmanager.api.modules.customers.dto.request.UpdateCustomerRequest;
import com.victor.appointmentmanager.api.modules.customers.dto.response.CustomerResponse;
import com.victor.appointmentmanager.api.modules.customers.entity.Customer;
import com.victor.appointmentmanager.api.modules.customers.exception.CustomerNotFoundException;
import com.victor.appointmentmanager.api.modules.customers.mapper.CustomerMapper;
import com.victor.appointmentmanager.api.modules.customers.repository.CustomerPhoneSearch;
import com.victor.appointmentmanager.api.modules.customers.repository.CustomerRepository;
import com.victor.appointmentmanager.api.modules.customers.service.CustomerService;
import com.victor.appointmentmanager.api.security.CurrentUserProvider;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CustomerServiceImpl implements CustomerService {

    private final CustomerRepository customerRepository;
    private final AppointmentRepository appointmentRepository;
    private final ConversationRepository conversationRepository;
    private final ConversationMessageRepository conversationMessageRepository;
    private final ConversationStateRepository conversationStateRepository;
    private final PermanentDeletionAuditLogger auditLogger;
    private final BusinessRepository businessRepository;
    private final CustomerMapper customerMapper;
    private final CurrentUserProvider currentUserProvider;

    @Override
    @Transactional
    public CustomerResponse create(CreateCustomerRequest request) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        Business business = findActiveBusinessOrThrow(businessId);
        assertPhoneIsAvailable(businessId, request.getPhone(), null);

        Customer customer = customerMapper.toEntity(request);
        customer.setBusiness(business);
        customer.setPhone(PhoneNumbers.normalize(request.getPhone(), business.getTimezone()));

        Customer saved = customerRepository.save(customer);
        return customerMapper.toDto(saved);
    }

    @Override
    @Transactional
    public CustomerResponse update(Long id, UpdateCustomerRequest request) {
        Customer customer = findOwnedByIdOrThrow(id);

        Long businessId = customer.getBusiness().getId();
        String timezone = customer.getBusiness().getTimezone();
        String currentPhone = customer.getPhone();
        String newPhone = PhoneNumbers.normalize(request.getPhone(), timezone);
        boolean sameNumber = newPhone.equals(PhoneNumbers.normalize(currentPhone, timezone));
        if (!sameNumber) {
            assertPhoneIsAvailable(businessId, request.getPhone(), customer.getId());
        } else if (!newPhone.equals(currentPhone)
                && customerRepository.existsByBusinessIdAndPhone(businessId, newPhone)) {
            // Duplicado anterior a la unificación de formatos: otro cliente ya usa el formato único.
            // Se conserva el actual para poder seguir editando este registro.
            newPhone = currentPhone;
        }

        customerMapper.updateEntityFromRequest(request, customer);
        customer.setPhone(newPhone);

        Customer updated = customerRepository.save(customer);
        return customerMapper.toDto(updated);
    }

    @Override
    @Transactional(readOnly = true)
    public CustomerResponse findById(Long id) {
        return customerMapper.toDto(findOwnedByIdOrThrow(id));
    }

    @Override
    @Transactional(readOnly = true)
    public Page<CustomerResponse> findAll(String name, Pageable pageable) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        String searchTerm = name != null ? name : "";
        return customerRepository.searchActiveByBusinessAndName(businessId, searchTerm, pageable)
                .map(customerMapper::toDto);
    }

    @Override
    @Transactional(readOnly = true)
    public CustomerResponse findByPhone(String phone) {
        Long businessId = currentUserProvider.getCurrentBusinessId();

        Customer customer = customerRepository.findByBusinessIdAndPhoneAndActiveTrue(businessId, phone)
                .or(() -> CustomerPhoneSearch.equivalents(customerRepository, businessId, phone).stream()
                        .filter(match -> Boolean.TRUE.equals(match.getActive()))
                        .findFirst())
                .orElseThrow(() -> new CustomerNotFoundException(
                        "Cliente no encontrado con teléfono '" + phone + "' en el negocio " + businessId));

        return customerMapper.toDto(customer);
    }

    @Override
    @Transactional
    public void delete(Long id) {
        Customer customer = findOwnedByIdOrThrow(id);
        customer.setActive(false);
        customerRepository.save(customer);
    }

    /**
     * Eliminación física, para clientes activos o inactivos. Bloqueada si el cliente tiene citas de
     * cualquier estado. El historial de WhatsApp se conserva: conversaciones y mensajes quedan con
     * {@code customer_id = NULL} (columnas nullable) y el estado transitorio del bot del cliente se borra
     * (se recrea solo en el próximo mensaje). Todo ocurre en la misma transacción y acotado al negocio y al
     * cliente.
     */
    @Override
    @Transactional
    public void deletePermanently(Long id) {
        Long businessId = currentUserProvider.getCurrentBusinessId();
        Customer customer = customerRepository.findByIdAndBusinessIdForUpdate(id, businessId)
                .orElseThrow(() -> new CustomerNotFoundException("Cliente no encontrado con id " + id));

        if (appointmentRepository.existsByBusinessIdAndCustomerId(businessId, id)) {
            throw new BusinessException(
                    "No se puede eliminar definitivamente el cliente porque tiene citas asociadas.");
        }

        try {
            conversationMessageRepository.clearCustomerReference(businessId, id);
            conversationRepository.clearCustomerReference(businessId, id);
            conversationStateRepository.deleteByBusinessIdAndCustomerId(businessId, id);
            customerRepository.delete(customer);
            customerRepository.flush();
        } catch (DataIntegrityViolationException ex) {
            throw new BusinessException("No se puede eliminar definitivamente el cliente porque fue vinculado a "
                    + "otros registros mientras se procesaba la solicitud. Intente nuevamente.");
        }
        auditLogger.recordAfterCommit("CUSTOMER", id, businessId);
    }

    private Customer findOwnedByIdOrThrow(Long id) {
        return customerRepository.findByIdAndBusinessIdAndActiveTrue(id, currentUserProvider.getCurrentBusinessId())
                .orElseThrow(() -> new CustomerNotFoundException("Cliente no encontrado con id " + id));
    }

    private Business findActiveBusinessOrThrow(Long businessId) {
        return businessRepository.findByIdAndActiveTrue(businessId)
                .orElseThrow(() -> new ResourceNotFoundException("Negocio no encontrado con id " + businessId));
    }

    /** Ningún otro cliente del negocio puede tener el mismo número, esté escrito como esté. */
    private void assertPhoneIsAvailable(Long businessId, String phone, Long ownCustomerId) {
        if (customerRepository.existsByBusinessIdAndPhone(businessId, phone)
                || CustomerPhoneSearch.equivalents(customerRepository, businessId, phone).stream()
                        .anyMatch(match -> !match.getId().equals(ownCustomerId))) {
            throw new BusinessException("Ya existe un cliente con el teléfono '" + phone + "' en este negocio");
        }
    }

}
