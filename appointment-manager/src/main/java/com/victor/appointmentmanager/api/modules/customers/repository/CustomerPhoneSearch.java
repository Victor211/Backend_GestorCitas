package com.victor.appointmentmanager.api.modules.customers.repository;

import com.victor.appointmentmanager.api.common.util.PhoneNumbers;
import com.victor.appointmentmanager.api.modules.customers.entity.Customer;

import java.util.List;
import java.util.Set;

/**
 * Búsqueda de clientes por teléfono sin importar cómo esté escrito. Quien llama busca primero la
 * coincidencia exacta y recurre a esta solo si no la hay.
 */
public final class CustomerPhoneSearch {

    private CustomerPhoneSearch() {
    }

    /** Coincidencias en cualquier estado, activos primero. */
    public static List<Customer> equivalents(CustomerRepository repository, Long businessId, String phone) {
        Set<String> anyBusiness = PhoneNumbers.equivalents(phone);
        if (anyBusiness.isEmpty()) {
            return List.of();
        }
        Set<String> paraguayOnly = PhoneNumbers.paraguayanEquivalents(phone);
        return repository.findByEquivalentPhone(businessId, anyBusiness,
                paraguayOnly.isEmpty() ? anyBusiness : paraguayOnly);
    }

}
