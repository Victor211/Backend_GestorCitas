package com.victor.appointmentmanager.api.shared.repository;

import com.victor.appointmentmanager.api.modules.whatsapp.config.YCloudProperties;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.enums.WhatsAppProvider;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Sin ninguna propiedad de YCloud configurada: que el contexto levante prueba que son opcionales. */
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
        "app.whatsapp.base-url=https://graph.example.com",
        "app.ycloud.api-key=",
        "app.ycloud.webhook-secret="
})
@Transactional
class BusinessWhatsAppProviderIntegrationTest {

    private static final String SENDER = "+595981123456";

    @Autowired
    private BusinessRepository businessRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private YCloudProperties yCloudProperties;

    @Test
    void startsWithoutYCloudCredentials() {
        assertThat(yCloudProperties.getApiKey()).isEmpty();
        assertThat(yCloudProperties.getWebhookSecret()).isEmpty();
        assertThat(yCloudProperties.getBaseUrl()).isEqualTo("https://api.ycloud.com/v2");
    }

    @Test
    void newBusinessesDefaultToMeta() {
        Business saved = businessRepository.saveAndFlush(business());
        entityManager.clear();

        Business stored = businessRepository.findById(saved.getId()).orElseThrow();
        assertThat(stored.getWhatsappProvider()).isEqualTo(WhatsAppProvider.META);
        assertThat(stored.getWhatsappSenderPhone()).isNull();
    }

    @Test
    void rowsInsertedWithoutTheNewColumnsAreMeta() {
        jdbcTemplate.update("insert into businesses (name, timezone, active, created_at, updated_at) "
                + "values ('Negocio anterior', 'America/Asuncion', true, current_timestamp, current_timestamp)");

        assertThat(jdbcTemplate.queryForObject(
                "select whatsapp_provider from businesses where name = 'Negocio anterior'", String.class))
                .isEqualTo("META");
    }

    @Test
    void providerIsPersistedAsItsName() {
        Business saved = businessRepository.saveAndFlush(yCloudBusiness(SENDER));

        assertThat(jdbcTemplate.queryForObject(
                "select whatsapp_provider from businesses where id = ?", String.class, saved.getId()))
                .isEqualTo("YCLOUD");
    }

    @ParameterizedTest
    @ValueSource(strings = {"+595981123456", "595981123456", "+595 981 123-456", " +595 (981) 123.456 "})
    void findsTheYCloudBusinessHoweverTheNumberIsWritten(String received) {
        Business saved = businessRepository.saveAndFlush(yCloudBusiness(SENDER));

        assertThat(businessRepository.findActiveYCloudBusinessBySenderPhone(received))
                .map(Business::getId).contains(saved.getId());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"0981123456", "+595981123457", "+59598112345", "no es un número"})
    void doesNotFindItWithAnyOtherValue(String received) {
        businessRepository.saveAndFlush(yCloudBusiness(SENDER));

        assertThat(businessRepository.findActiveYCloudBusinessBySenderPhone(received)).isEmpty();
    }

    @Test
    void eachNumberResolvesToItsOwnBusiness() {
        Business first = businessRepository.saveAndFlush(yCloudBusiness(SENDER));
        Business second = businessRepository.saveAndFlush(yCloudBusiness("+595981999999"));

        assertThat(businessRepository.findActiveYCloudBusinessBySenderPhone(SENDER))
                .map(Business::getId).contains(first.getId());
        assertThat(businessRepository.findActiveYCloudBusinessBySenderPhone("+595981999999"))
                .map(Business::getId).contains(second.getId());
    }

    @Test
    void aMetaBusinessIsNotFoundAsYCloudEvenWithTheSameNumber() {
        Business meta = business();
        meta.setWhatsappSenderPhone(SENDER);
        businessRepository.saveAndFlush(meta);

        assertThat(businessRepository.findActiveYCloudBusinessBySenderPhone(SENDER)).isEmpty();
    }

    @Test
    void anInactiveBusinessIsNotFound() {
        Business inactive = yCloudBusiness(SENDER);
        inactive.setActive(false);
        businessRepository.saveAndFlush(inactive);

        assertThat(businessRepository.findActiveYCloudBusinessBySenderPhone(SENDER)).isEmpty();
    }

    @Test
    void theSameNumberWrittenDifferentlyIsADuplicate() {
        businessRepository.saveAndFlush(yCloudBusiness(SENDER));

        assertThatThrownBy(() -> businessRepository.saveAndFlush(yCloudBusiness("595 981 123456")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void manyBusinessesCanHaveNoSenderPhone() {
        businessRepository.saveAndFlush(business());
        businessRepository.saveAndFlush(business());
    }

    @Test
    void yCloudRequiresASenderPhone() {
        assertThatThrownBy(() -> businessRepository.saveAndFlush(yCloudBusiness(null)))
                .hasStackTraceContaining("requiere whatsappSenderPhone");
    }

    @Test
    void aSenderPhoneThatIsNotE164IsRejected() {
        assertThatThrownBy(() -> businessRepository.saveAndFlush(yCloudBusiness("0981123456")))
                .hasStackTraceContaining("ConstraintViolation");
    }

    @Test
    void metaLookupByPhoneNumberIdKeepsWorking() {
        Business meta = business();
        meta.setWhatsappPhoneNumberId("meta-phone-id");
        Business saved = businessRepository.saveAndFlush(meta);

        assertThat(businessRepository.findByWhatsappPhoneNumberIdAndActiveTrue("meta-phone-id"))
                .map(Business::getId).contains(saved.getId());
    }

    private static Business business() {
        Business business = new Business();
        business.setName("Negocio de prueba");
        business.setTimezone("America/Asuncion");
        business.setActive(true);
        return business;
    }

    private static Business yCloudBusiness(String senderPhone) {
        Business business = business();
        business.setWhatsappProvider(WhatsAppProvider.YCLOUD);
        business.setWhatsappSenderPhone(senderPhone);
        return business;
    }

}
