package com.victor.appointmentmanager.api.modules.ai.service.impl;

import com.victor.appointmentmanager.api.modules.customers.entity.Customer;
import com.victor.appointmentmanager.api.modules.customers.repository.CustomerPhoneSearch;
import com.victor.appointmentmanager.api.modules.customers.repository.CustomerRepository;
import com.victor.appointmentmanager.api.shared.entity.Business;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resuelve la identidad del Customer a partir del {@code sender_phone} que ya entrega el
 * webhook de WhatsApp (o el request del panel autenticado). El teléfono es siempre el dato
 * confiable: nunca se le vuelve a preguntar al cliente. Cuando no existe un Customer activo con
 * ese teléfono, este componente crea uno nuevo (o reactiva uno inactivo con el mismo teléfono,
 * para no violar el unique constraint business_id+phone) a partir del texto de nombre que el
 * cliente respondió — sin depender de la IA para reconocerlo.
 */
@Component
@RequiredArgsConstructor
public class CustomerIdentityResolver {

    private static final Pattern NAME_LEAD_IN = Pattern.compile("(?i)^(soy|me llamo|mi nombre es)\\s+");

    /** "sí, soy Ana", "ok, Ana": la cortesía inicial no forma parte del nombre. */
    private static final Pattern COURTESY_LEAD_IN =
            Pattern.compile("(?iu)^(?:s[ií]|ok|dale|claro|hola)(?:[\\s,.!]+|$)");
    private static final Pattern TRAILING_THANKS = Pattern.compile("(?iu)[\\s,.]+(?:muchas\\s+)?gracias$");
    private static final Pattern SYMBOLS = Pattern.compile("[\\p{So}\\p{Sk}\\x{FE0F}\\x{200D}]");
    private static final Pattern TRAILING_PUNCTUATION = Pattern.compile("[\\s,.!]+$");
    /** Palabras con letras, admitiendo apóstrofos, guiones e iniciales ("O'Brien", "J. Pérez"). */
    private static final Pattern NAME_SHAPE =
            Pattern.compile("^\\p{L}[\\p{L}\\p{M}'’.\\-]*(?:\\s+\\p{L}[\\p{L}\\p{M}'’.\\-]*)*$");
    /** Si aparece alguna (sin acentos), el mensaje es una frase y no un nombre. */
    private static final Set<String> NON_NAME_WORDS = Set.of(
            "no", "si", "ok", "dale", "hola", "gracias", "quiero", "quisiera", "prefiero", "puedo", "puede",
            "mejor", "pero", "para", "por", "favor", "que", "como", "cuando", "cuanto", "donde",
            "hora", "horas", "horario", "turno", "reserva", "reservar", "cita", "cancelar", "cancela",
            "cambiar", "cambiemos", "confirmo", "confirmar", "otro", "otra", "hoy", "manana", "tarde", "noche",
            "lunes", "martes", "miercoles", "jueves", "viernes", "sabado", "con", "es", "mi", "las",
            "precio", "sale", "cuesta", "tienen", "hay", "esta", "nada", "olvidalo", "dejalo", "dejemos");
    private static final int MAX_NAME_WORDS = 8;
    private static final int MAX_NAME_PART_LENGTH = 100;

    private final CustomerRepository customerRepository;

    public Optional<Customer> findActive(Long businessId, String phone) {
        return customerRepository.findByBusinessIdAndPhoneAndActiveTrue(businessId, phone)
                .or(() -> CustomerPhoneSearch.equivalents(customerRepository, businessId, phone).stream()
                        .filter(customer -> Boolean.TRUE.equals(customer.getActive()))
                        .findFirst());
    }

    /**
     * Devuelve el nombre contenido en el mensaje, o vacío si no parece un nombre (una frase, una
     * pregunta, números o un texto que no entra en las columnas de Customer).
     */
    public Optional<String> extractName(String rawMessage) {
        if (rawMessage == null) {
            return Optional.empty();
        }
        String text = SYMBOLS.matcher(rawMessage).replaceAll("").trim();
        text = COURTESY_LEAD_IN.matcher(text).replaceFirst("");
        text = TRAILING_THANKS.matcher(text).replaceFirst("");
        text = TRAILING_PUNCTUATION.matcher(stripLeadIn(text)).replaceFirst("");

        if (!NAME_SHAPE.matcher(text).matches()) {
            return Optional.empty();
        }
        String[] words = text.split("\\s+");
        if (words.length > MAX_NAME_WORDS || Arrays.stream(words).anyMatch(this::isNonNameWord)) {
            return Optional.empty();
        }
        String[] parts = splitName(text);
        boolean fits = parts[0].length() <= MAX_NAME_PART_LENGTH
                && (parts[1] == null || parts[1].length() <= MAX_NAME_PART_LENGTH);
        return fits ? Optional.of(text) : Optional.empty();
    }

    private boolean isNonNameWord(String word) {
        String normalized = Normalizer.normalize(word.toLowerCase(Locale.ROOT), Normalizer.Form.NFD)
                .replaceAll("[^a-z]", "");
        return NON_NAME_WORDS.contains(normalized);
    }

    @Transactional
    public Customer createFromName(Business business, String phone, String rawNameText) {
        String[] parts = splitName(stripLeadIn(rawNameText));

        // Un cliente guardado con otra escritura del mismo número se reutiliza (y queda con la que
        // entrega WhatsApp) en vez de duplicarse; se bloquea igual que en la coincidencia exacta.
        Customer customer = customerRepository.findByBusinessIdAndPhone(business.getId(), phone)
                .or(() -> CustomerPhoneSearch.equivalents(customerRepository, business.getId(), phone).stream()
                        .findFirst()
                        .flatMap(match -> customerRepository.findByIdAndBusinessIdForUpdate(
                                match.getId(), business.getId())))
                .orElseGet(Customer::new);
        customer.setBusiness(business);
        customer.setPhone(phone);
        customer.setFirstName(parts[0]);
        customer.setLastName(parts[1]);
        customer.setActive(true);

        return customerRepository.save(customer);
    }

    private String stripLeadIn(String rawNameText) {
        String trimmed = rawNameText == null ? "" : rawNameText.trim();
        Matcher matcher = NAME_LEAD_IN.matcher(trimmed);
        if (!matcher.find()) {
            return trimmed;
        }
        String remainder = trimmed.substring(matcher.end()).trim();
        return remainder.isEmpty() ? trimmed : remainder;
    }

    private String[] splitName(String cleaned) {
        String[] tokens = cleaned.split("\\s+", 2);
        String firstName = tokens[0];
        String lastName = tokens.length > 1 ? tokens[1] : null;
        return new String[] {firstName, lastName};
    }

}
