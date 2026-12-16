package com.victor.appointmentmanager.api.shared.entity;

import com.victor.appointmentmanager.api.common.entity.AuditableEntity;
import com.victor.appointmentmanager.api.common.util.E164;
import com.victor.appointmentmanager.api.shared.enums.WhatsAppProvider;
import jakarta.persistence.UniqueConstraint;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.persistence.Column;
import com.victor.appointmentmanager.api.shared.enums.BusinessType;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "businesses",
        uniqueConstraints = @UniqueConstraint(name = "uk_businesses_whatsapp_sender_phone",
                columnNames = "whatsapp_sender_phone"))
public class Business extends AuditableEntity {

    @NotBlank
    @Size(max = 150)
    @Column(nullable = false, length = 150)
    private String name;

    @Size(max = 30)
    @Column(length = 30)
    private String phone;

    @Email
    @Column
    private String email;

    @Column
    private String address;

    @NotBlank
    @Column(nullable = false)
    private String timezone;

    @Column(unique = true)
    private String whatsappPhoneNumberId;

    @Column
    private String whatsappBusinessAccountId;

    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(name = "whatsapp_provider", nullable = false, length = 10,
            columnDefinition = "varchar(10) default 'META' not null")
    private WhatsAppProvider whatsappProvider = WhatsAppProvider.META;

    /** Número emisor en YCloud, en formato E.164. Los negocios de Meta no lo necesitan. */
    @Pattern(regexp = E164.REGEX)
    @Column(name = "whatsapp_sender_phone", length = 16)
    private String whatsappSenderPhone;

    public void setWhatsappSenderPhone(String whatsappSenderPhone) {
        this.whatsappSenderPhone = E164.normalize(whatsappSenderPhone);
    }

    @AssertTrue(message = "Un negocio con proveedor YCLOUD requiere whatsappSenderPhone")
    public boolean isWhatsappSenderPhonePresentForYCloud() {
        return whatsappProvider != WhatsAppProvider.YCLOUD || whatsappSenderPhone != null;
    }

    /** Qué reserva el cliente; define cómo se asignan los recursos y cómo los nombra el bot. */
    @Enumerated(EnumType.STRING)
    @Column(name = "business_type", nullable = false, length = 20,
            columnDefinition = "varchar(20) default 'APPOINTMENTS' not null")
    private BusinessType businessType = BusinessType.APPOINTMENTS;

    public boolean isSpaceRental() {
        return businessType == BusinessType.SPACE_RENTAL;
    }

}
