package com.victor.appointmentmanager.api.modules.customers.repository;

import com.victor.appointmentmanager.api.modules.ai.service.impl.CustomerIdentityResolver;
import com.victor.appointmentmanager.api.modules.customers.entity.Customer;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Reconocimiento de un cliente por teléfono contra la base real, sea cual sea la escritura guardada. */
@SpringBootTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.jwt.secret=test-only-dummy-secret-never-used-in-production-0123456789",
        "app.jwt.expiration=3600000",
        "app.openai.api-key=test-key",
        "app.whatsapp.access-token=test-access-token",
        "app.whatsapp.verify-token=test-verify-token",
        "app.whatsapp.app-secret=test-app-secret",
        "app.whatsapp.graph-api-version=v21.0",
        "app.whatsapp.base-url=https://graph.example.com"
})
@Transactional
class CustomerPhoneMatchingIntegrationTest {

    private static final String WHATSAPP_PHONE = "595981123456";

    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private BusinessRepository businessRepository;
    @Autowired
    private CustomerIdentityResolver resolver;

    @ParameterizedTest
    @ValueSource(strings = {"595981123456", "+595981123456", "+595 981 123-456", "0981 123456",
            "(0981) 123.456", "00595981123456", "+595 0981 123456"})
    void recognizesTheSenderWhateverTheStoredFormat(String stored) {
        Business business = business("America/Asuncion");
        Customer saved = customer(business, stored, "Juan", true);

        assertThat(resolver.findActive(business.getId(), WHATSAPP_PHONE)).map(Customer::getId)
                .contains(saved.getId());
    }

    @Test
    void localParaguayanFormatIsNotAssumedForOtherCountries() {
        Business business = business("America/Argentina/Buenos_Aires");
        customer(business, "0981123456", "Juan", true);

        assertThat(resolver.findActive(business.getId(), WHATSAPP_PHONE)).isEmpty();
    }

    @Test
    void customersAreToldApartOnlyByPhoneEvenWithTheSameName() {
        Business business = business("America/Asuncion");
        Customer first = customer(business, "+595981123456", "Juan", true);
        Customer second = customer(business, "+595981999999", "Juan", true);

        assertThat(resolver.findActive(business.getId(), "595981123456")).map(Customer::getId)
                .contains(first.getId());
        assertThat(resolver.findActive(business.getId(), "595981999999")).map(Customer::getId)
                .contains(second.getId());
        assertThat(resolver.findActive(business.getId(), "595981000000")).isEmpty();
    }

    @Test
    void neverMatchesACustomerOfAnotherBusiness() {
        customer(business("America/Asuncion"), "+595981123456", "Juan", true);

        assertThat(resolver.findActive(business("America/Asuncion").getId(), WHATSAPP_PHONE)).isEmpty();
    }

    @Test
    void registeringAnInactiveCustomerWrittenDifferentlyReusesItInsteadOfDuplicating() {
        Business business = business("America/Asuncion");
        Customer inactive = customer(business, "0981123456", "Juan", false);

        Customer registered = resolver.createFromName(business, WHATSAPP_PHONE, "Juan Benítez");

        assertThat(registered.getId()).isEqualTo(inactive.getId());
        assertThat(registered.getPhone()).isEqualTo(WHATSAPP_PHONE);
        assertThat(registered.getActive()).isTrue();
    }

    private Business business(String timezone) {
        Business business = new Business();
        business.setName("Negocio " + UUID.randomUUID());
        business.setTimezone(timezone);
        return businessRepository.save(business);
    }

    private Customer customer(Business business, String phone, String firstName, boolean active) {
        Customer customer = new Customer();
        customer.setBusiness(business);
        customer.setPhone(phone);
        customer.setFirstName(firstName);
        customer.setActive(active);
        return customerRepository.saveAndFlush(customer);
    }

}
