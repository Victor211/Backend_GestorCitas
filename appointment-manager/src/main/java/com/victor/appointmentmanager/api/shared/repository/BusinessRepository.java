package com.victor.appointmentmanager.api.shared.repository;

import com.victor.appointmentmanager.api.common.util.E164;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.enums.WhatsAppProvider;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface BusinessRepository extends JpaRepository<Business, Long> {

    Optional<Business> findByIdAndActiveTrue(Long id);

    Optional<Business> findByWhatsappPhoneNumberIdAndActiveTrue(String whatsappPhoneNumberId);

    Optional<Business> findByWhatsappProviderAndWhatsappSenderPhoneAndActiveTrue(
            WhatsAppProvider whatsappProvider, String whatsappSenderPhone);

    /**
     * Negocio activo con proveedor YCLOUD y exactamente ese número emisor, una vez llevado a E.164.
     * Un número vacío o inválido no identifica a ningún negocio.
     */
    default Optional<Business> findActiveYCloudBusinessBySenderPhone(String senderPhone) {
        String normalized = E164.normalize(senderPhone);
        if (!E164.isValid(normalized)) {
            return Optional.empty();
        }
        return findByWhatsappProviderAndWhatsappSenderPhoneAndActiveTrue(WhatsAppProvider.YCLOUD, normalized);
    }

}
