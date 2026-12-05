package com.victor.appointmentmanager.api.modules.ai.format;

import com.victor.appointmentmanager.api.modules.appointments.dto.response.AppointmentResponse;
import com.victor.appointmentmanager.api.modules.appointments.service.AvailabilityReason;
import com.victor.appointmentmanager.api.modules.employees.entity.Employee;
import com.victor.appointmentmanager.api.modules.schedule.entity.Schedule;
import com.victor.appointmentmanager.api.modules.services.entity.Service;
import com.victor.appointmentmanager.api.shared.entity.Business;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Único responsable de redactar el texto final que ve el cliente por WhatsApp, a partir de datos
 * ya resueltos (entidades reales, nunca repositorios). Deliberadamente sin efectos secundarios:
 * no toca {@code ConversationState} ni decide ningún dato de negocio, solo lo traduce a texto
 * breve en español. {@code ConversationServiceImpl} sigue siendo quien decide QUÉ responder; esta
 * clase decide CÓMO redactarlo.
 */
@Component
@RequiredArgsConstructor
public class ConversationReplyFormatter {

    private static final DateTimeFormatter DAY_MONTH_FORMATTER = DateTimeFormatter.ofPattern("dd/MM");
    private static final DateTimeFormatter LOCAL_DATE_FORMATTER =
            DateTimeFormatter.ofPattern("d 'de' MMMM 'de' yyyy", Locale.of("es", "ES"));
    private static final DateTimeFormatter LOCAL_TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm");
    private static final String GREETING_PREFIX_TEMPLATE = "Hola 👋 Soy el asistente virtual de %s. ";
    private static final String NO_SERVICES_REPLY = "Por el momento no tenemos servicios cargados.";

    /** Franja "Mañana" = antes de esta hora local; "Tarde" = esta hora en adelante. Regla simple, sin turno "Noche". */
    private static final LocalTime AFTERNOON_START = LocalTime.NOON;
    /**
     * Tope de horarios mostrados por franja (Mañana/Tarde) dentro de un mismo día, puramente de
     * presentación: WhatsApp no debe recibir un mensaje larguísimo aunque un día tenga muchísimos
     * slots libres. No limita cuántos slots calcula/trae AppointmentService (ver
     * ConversationServiceImpl#MAX_AVAILABILITY_SLOTS_PER_EMPLOYEE para ese tope, que ahora solo
     * evita traer de más, no trunca la presentación). Cuando una franja tiene más, se indica
     * cuántos horarios más existen en vez de omitirlos en silencio.
     */
    private static final int MAX_SLOTS_PER_PERIOD = 8;
    private static final String SLOT_PICK_PROMPT =
            "¿Qué horario preferís? También podés indicarme otra hora y verifico si está disponible.";
    /** "29 de noviembre a las 10:00": un día y hora que el bot interpreta sin depender del contexto. */
    private static final DateTimeFormatter EXAMPLE_DATE_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("d 'de' MMMM 'a las' HH:mm", Locale.of("es", "ES"));

    /**
     * Agrega a una pregunta un ejemplo de cómo puede responderla el cliente. Cada ejemplo debe ser
     * una respuesta que el bot realmente entienda en la etapa en la que se muestra.
     */
    public static String withExample(String question, String example) {
        return question + "\n\nPor ejemplo: " + example;
    }

    /** Hora de ejemplo distinta de la que se está rechazando; siempre inequívoca (sin AM/PM). */
    public String exampleTime(ZonedDateTime rejected) {
        return rejected.getHour() == 15 ? "16:00" : "15:00";
    }

    private final GuaraniAmountFormatter guaraniAmountFormatter;

    public String greetingPrefix(Business business) {
        return String.format(GREETING_PREFIX_TEMPLATE, business.getName());
    }

    /** Saludo completo y determinístico para un "Hola" puro en una conversación limpia. */
    public String pureGreeting(Business business) {
        return withExample(greetingPrefix(business)
                        + "¿Te ayudo a reservar un turno o necesitás información sobre nuestros servicios?",
                "\"quiero un turno mañana a las 15\" o \"¿qué servicios tienen?\"");
    }

    // ---------------------------------------------------------------------------------------
    // Menú principal (GS-BOT-003). Las opciones 1..4 se resuelven en el orquestador, en Java.
    // ---------------------------------------------------------------------------------------

    private static final String MENU_OPTIONS = "¿En qué puedo ayudarte?\n\n"
            + "1. 📅 Reservar un turno\n"
            + "2. ❌ Cancelar un turno\n"
            + "3. 🔄 Cambiar un turno\n"
            + "4. ℹ️ Información del negocio\n\n"
            + "Respondé con el número de la opción o escribí lo que necesitás.\n\n"
            + "Por ejemplo: \"1\" o \"quiero un turno mañana a las 15\"";

    /** Bienvenida con el nombre real del negocio y el menú principal. */
    public String welcomeMenu(Business business) {
        return "Hola 👋 Soy el asistente virtual de " + business.getName() + ".\n\n" + MENU_OPTIONS;
    }

    /** Solo las opciones (sin repetir la presentación), para el comando "menú" o un saludo repetido. */
    public String menuOptions() {
        return MENU_OPTIONS;
    }

    public String invalidMenuOption() {
        return "Esa opción no es válida.\n\n" + MENU_OPTIONS;
    }

    /**
     * Información pública del negocio, solo con datos configurados (nombre, dirección, teléfono y
     * horarios de atención de los empleados activos); lo que falta se omite o se indica como no
     * disponible. Nunca incluye ids, email, ni datos de integración.
     */
    public String businessInfo(Business business, List<Schedule> schedules) {
        List<String> lines = new ArrayList<>();
        lines.add("ℹ️ " + business.getName());
        if (business.getAddress() != null && !business.getAddress().isBlank()) {
            lines.add("📍 Dirección: " + business.getAddress().trim());
        }
        if (business.getPhone() != null && !business.getPhone().isBlank()) {
            lines.add("📞 Teléfono: " + business.getPhone().trim());
        }
        List<String> hours = openingHoursLines(schedules);
        lines.add(hours.isEmpty()
                ? "🕒 Horarios de atención: no disponibles por el momento."
                : "🕒 Horarios de atención:\n" + String.join("\n", hours));
        return String.join("\n", lines) + "\n\n¿Querés reservar un turno? Escribí *menú* para ver las opciones.";
    }

    /** Une los horarios de todos los empleados por día y agrupa días consecutivos con el mismo texto. */
    private List<String> openingHoursLines(List<Schedule> schedules) {
        Map<DayOfWeek, String> hoursByDay = new LinkedHashMap<>();
        for (DayOfWeek day : DayOfWeek.values()) {
            List<Schedule> daySchedules = schedules.stream()
                    .filter(s -> s.getDayOfWeek() == day)
                    .sorted(java.util.Comparator.comparing(Schedule::getStartTime))
                    .toList();
            if (daySchedules.isEmpty()) {
                continue;
            }
            List<LocalTime[]> merged = new ArrayList<>();
            for (Schedule s : daySchedules) {
                LocalTime[] last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
                if (last != null && !s.getStartTime().isAfter(last[1])) {
                    if (s.getEndTime().isAfter(last[1])) {
                        last[1] = s.getEndTime();
                    }
                } else {
                    merged.add(new LocalTime[] {s.getStartTime(), s.getEndTime()});
                }
            }
            hoursByDay.put(day, merged.stream()
                    .map(r -> LOCAL_TIME_FORMATTER.format(r[0]) + " a " + LOCAL_TIME_FORMATTER.format(r[1]))
                    .collect(Collectors.joining(" y ")));
        }

        List<String> result = new ArrayList<>();
        DayOfWeek groupStart = null;
        DayOfWeek previous = null;
        String groupHours = null;
        for (Map.Entry<DayOfWeek, String> entry : hoursByDay.entrySet()) {
            boolean continues = previous != null && entry.getKey() == previous.plus(1)
                    && entry.getValue().equals(groupHours);
            if (!continues) {
                if (groupStart != null) {
                    result.add(dayRange(groupStart, previous) + ": " + groupHours);
                }
                groupStart = entry.getKey();
                groupHours = entry.getValue();
            }
            previous = entry.getKey();
        }
        if (groupStart != null) {
            result.add(dayRange(groupStart, previous) + ": " + groupHours);
        }
        return result;
    }

    private String dayRange(DayOfWeek from, DayOfWeek to) {
        if (from == to) {
            return dayName(from);
        }
        return dayName(from) + (to == from.plus(1) ? " y " : " a ") + dayName(to).toLowerCase(Locale.of("es", "ES"));
    }

    private String dayName(DayOfWeek day) {
        String name = day.getDisplayName(TextStyle.FULL, Locale.of("es", "ES"));
        return name.substring(0, 1).toUpperCase(Locale.of("es", "ES")) + name.substring(1);
    }

    /**
     * Catálogo numerado consecutivamente desde 1 en el orden recibido. Quien llama es responsable
     * de guardar esa misma lista ordenada (ConversationState#offerServices): el número que ve el
     * cliente es la posición en ella, nunca un id de base de datos.
     */
    public String serviceList(List<Service> services) {
        return serviceList(null, services);
    }

    public String serviceList(Business business, List<Service> services) {
        return serviceList(business, services, isRental(business)
                ? "Claro 😊 Estos son nuestros espacios:" : "Claro 😊 Estos son nuestros servicios:");
    }

    /** Igual que {@link #serviceList(List)} pero tras una opción numérica que ya no es válida. */
    public String serviceListAfterInvalidOption(List<Service> services) {
        return serviceListAfterInvalidOption(null, services);
    }

    public String serviceListAfterInvalidOption(Business business, List<Service> services) {
        return serviceList(business, services, "Esa opción no está disponible. " + (isRental(business)
                ? "Estos son nuestros espacios:" : "Estos son nuestros servicios:"));
    }

    /** Catálogo acotado a los servicios que coinciden con lo que escribió el cliente. */
    public String ambiguousServiceList(List<Service> services) {
        return ambiguousServiceList(null, services);
    }

    public String ambiguousServiceList(Business business, List<Service> services) {
        return serviceList(business, services, isRental(business)
                ? "Hay varios espacios que coinciden:" : "Hay varios servicios que coinciden:");
    }

    /** Varios profesionales (o espacios) coinciden con el nombre indicado. */
    public String ambiguousEmployees(List<Employee> candidates) {
        return ambiguousEmployees(null, candidates);
    }

    public String ambiguousEmployees(Business business, List<Employee> candidates) {
        String names = joinWithAnd(candidates.stream().map(this::employeeDisplayName).toList());
        String first = employeeDisplayName(candidates.get(0));
        if (isRental(business)) {
            return withExample("Hay más de un lugar con ese nombre: " + names + ". ¿Cuál preferís?",
                    "\"" + first + "\"");
        }
        return withExample("Hay más de un profesional con ese nombre: " + names + ". ¿Con cuál preferís?",
                "\"con " + first + "\"");
    }

    private String serviceList(Business business, List<Service> services, String intro) {
        if (services.isEmpty()) {
            return isRental(business) ? "Por el momento no tenemos espacios cargados." : NO_SERVICES_REPLY;
        }
        boolean rental = isRental(business);
        String lines = IntStream.range(0, services.size())
                .mapToObj(i -> (i + 1) + ". " + services.get(i).getName() + " — "
                        + guaraniAmountFormatter.format(services.get(i).getPrice())
                        + (rental ? perUnit(services.get(i).getDurationMinutes()) : ""))
                .collect(Collectors.joining("\n"));
        String ask = rental
                ? "\n\n¿Qué te gustaría reservar?\nRespondé con el número de la opción o el nombre."
                : "\n\n¿Cuál te gustaría reservar?\nRespondé con el número de la opción o el nombre del servicio.";
        return withExample(intro + "\n\n" + lines + ask, "\"1\" o \"" + services.get(0).getName() + "\"");
    }

    public String confirmationQuestion(Business business, Service service, Employee employee, Instant startAt) {
        return confirmationQuestion(business, service, employee, startAt, 1);
    }

    /** En alquiler muestra el tramo completo ("de 18:00 a 21:00"), las horas y el total. */
    public String confirmationQuestion(Business business, Service service, Employee employee, Instant startAt,
                                       int units) {
        ZonedDateTime localStart = startAt.atZone(ZoneId.of(business.getTimezone()));
        String when = describeDate(localStart) + " a las " + LOCAL_TIME_FORMATTER.format(localStart);
        String proposal;
        if (isRental(business)) {
            int totalMinutes = service.getDurationMinutes() * units;
            ZonedDateTime localEnd = localStart.plusMinutes(totalMinutes);
            proposal = "Tenemos lugar para " + service.getName() + " " + describeDate(localStart) + " de "
                    + LOCAL_TIME_FORMATTER.format(localStart) + " a " + LOCAL_TIME_FORMATTER.format(localEnd)
                    + " en " + employeeDisplayName(employee) + " (" + durationText(totalMinutes) + ") por "
                    + guaraniAmountFormatter.format(service.getPrice().multiply(java.math.BigDecimal.valueOf(units)));
        } else {
            proposal = employeeDisplayName(employee) + " está disponible " + when + " para " + service.getName()
                    + " por " + guaraniAmountFormatter.format(service.getPrice());
        }
        return proposal + ". ¿Confirmás?\n\nRespondé con Sí o No."
                + "\n\nPor ejemplo: \"sí\" para reservar, \"no\" para cancelar o \"mejor a las "
                + exampleTime(localStart) + "\" para cambiar la hora.";
    }

    /** Pregunta cuántas horas (o bloques del tipo de espacio) quiere reservar el cliente. */
    public String askUnits(Service service, int maxUnits) {
        String price = guaraniAmountFormatter.format(service.getPrice());
        if (service.getDurationMinutes() != null && service.getDurationMinutes() == 60) {
            return withExample("¿Por cuántas horas? Cada hora cuesta " + price + " (hasta " + maxUnits + " horas).",
                    "\"2\" o \"2 horas\"");
        }
        return withExample("¿Cuántos turnos de " + durationText(service.getDurationMinutes()) + " querés? Cada uno cuesta "
                + price + " (hasta " + maxUnits + ").", "\"2\"");
    }

    public String invalidUnits(int maxUnits) {
        return withExample("Se puede reservar entre 1 y " + maxUnits + " horas seguidas. ¿Por cuántas horas?",
                "\"2 horas\"");
    }

    /** Ningún espacio está libre durante todo el tramo pedido. */
    public String noAvailabilityForRange(ZonedDateTime localStart, ZonedDateTime localEnd) {
        return withExample("No hay ningún lugar libre " + describeDate(localStart) + " de "
                        + LOCAL_TIME_FORMATTER.format(localStart) + " a " + LOCAL_TIME_FORMATTER.format(localEnd)
                        + ". ¿Querés probar otro horario o menos horas?",
                "\"a las " + exampleTime(localStart) + "\" o \"1 hora\"");
    }

    /** {@code true} si el negocio alquila espacios (canchas, salones) en vez de dar turnos. */
    public static boolean isRental(Business business) {
        return business != null && business.isSpaceRental();
    }

    /** " por hora" o " cada 1 h 30 min": unidad de cobro de un tipo de espacio. */
    private static String perUnit(Integer minutes) {
        return minutes != null && minutes == 60 ? " por hora" : " cada " + durationText(minutes);
    }

    /** "1 hora", "2 horas", "1 h 30 min", "45 min". */
    public static String durationText(Integer minutes) {
        if (minutes == null) {
            return "";
        }
        int hours = minutes / 60;
        int rest = minutes % 60;
        if (hours == 0) {
            return rest + " min";
        }
        if (rest == 0) {
            return hours + (hours == 1 ? " hora" : " horas");
        }
        return hours + " h " + rest + " min";
    }

    /** "mañana de 18:00 a 21:00" (o "mañana a las 18:00" si no se conoce el fin). */
    private String rentalWhen(Business business, AppointmentResponse appointment) {
        ZoneId zone = ZoneId.of(business.getTimezone());
        ZonedDateTime start = appointment.getStartAt().atZone(zone);
        if (appointment.getEndAt() == null) {
            return describeDate(start) + " a las " + LOCAL_TIME_FORMATTER.format(start);
        }
        return describeDate(start) + " de " + LOCAL_TIME_FORMATTER.format(start) + " a "
                + LOCAL_TIME_FORMATTER.format(appointment.getEndAt().atZone(zone));
    }

    /** Une el servicio con el recurso: "con Juan Gómez" para un turno, "en Cancha 1" para un espacio. */
    private String withResource(Business business, String resourceName) {
        return (isRental(business) ? " en " : " con ") + resourceName;
    }

    /**
     * Mensaje de confirmación construido enteramente a partir del {@link AppointmentResponse} real
     * ya persistido. Nunca se redacta a partir de lo que la IA hubiera escrito: solo el resultado
     * verificado en base de datos determina qué se le comunica al cliente.
     */
    public String confirmationReply(Business business, AppointmentResponse response) {
        ZonedDateTime localStart = response.getStartAt().atZone(ZoneId.of(business.getTimezone()));
        String customerFirstName = firstNameOf(response.getCustomerName());

        String greeting = "✅ Listo" + (customerFirstName != null ? ", " + customerFirstName : "") + ". ";
        String when = describeDate(localStart) + " a las " + LOCAL_TIME_FORMATTER.format(localStart) + ".";
        if (isRental(business)) {
            String total = response.getTotalPrice() != null
                    ? " Total: " + guaraniAmountFormatter.format(response.getTotalPrice()) + "." : "";
            return greeting + "Tu reserva de " + response.getServiceName() + withResource(business,
                    response.getEmployeeName()) + " quedó confirmada para " + rentalWhen(business, response) + "."
                    + total;
        }
        return greeting + "Tu " + response.getServiceName() + " con " + response.getEmployeeName()
                + " quedó confirmado para " + when;
    }

    // ---------------------------------------------------------------------------------------
    // Cancelación / reprogramación de una cita existente. Todo se redacta a partir del
    // AppointmentResponse real (nunca del REPLY de la IA); los textos de éxito solo se usan con la
    // respuesta ya persistida.
    // ---------------------------------------------------------------------------------------

    private String describeAppointment(Business business, AppointmentResponse appointment) {
        ZonedDateTime local = appointment.getStartAt().atZone(ZoneId.of(business.getTimezone()));
        if (isRental(business)) {
            return appointment.getServiceName() + withResource(business, appointment.getEmployeeName()) + " "
                    + rentalWhen(business, appointment);
        }
        return appointment.getServiceName() + withResource(business, appointment.getEmployeeName()) + " "
                + describeDate(local) + " a las " + LOCAL_TIME_FORMATTER.format(local);
    }

    public String appointmentChoiceList(Business business, List<AppointmentResponse> appointments, String verb) {
        String lines = IntStream.range(0, appointments.size())
                .mapToObj(i -> (i + 1) + ". " + describeAppointment(business, appointments.get(i)))
                .collect(Collectors.joining("\n"));
        return withExample("Tenés varias reservas próximas:\n\n" + lines + "\n\n¿Cuál querés " + verb
                + "? Respondé con el número.", "\"1\"");
    }

    public String cancelQuestion(Business business, AppointmentResponse appointment) {
        return withExample("Encontré tu reserva de " + describeAppointment(business, appointment)
                        + ". ¿Querés cancelarla? Respondé sí o no.",
                "\"sí\" para cancelarla o \"no\" para conservarla.");
    }

    public String cancelDone(Business business, AppointmentResponse cancelled) {
        return "✅ Listo, cancelé tu reserva de " + describeAppointment(business, cancelled) + ".";
    }

    public String askNewTime(Business business, AppointmentResponse appointment) {
        return "Tu reserva es de " + describeAppointment(business, appointment) + ".\n\n"
                + "¿Para cuándo querés moverla?\n\n"
                + "Decime el día y la hora. Por ejemplo:\n"
                + "- \"Mañana a las 15\"\n"
                + "- \"El viernes a las 14\"\n"
                + "- \"El mismo día a las 15\" (solo cambia la hora)";
    }

    public String reschedulePrompt(Business business, AppointmentResponse original, Instant newStartAt) {
        ZonedDateTime newLocal = newStartAt.atZone(ZoneId.of(business.getTimezone()));
        return withExample("Tu reserva es de " + describeAppointment(business, original) + ". ¿Querés pasarla a "
                        + describeDate(newLocal) + " a las " + LOCAL_TIME_FORMATTER.format(newLocal)
                        + "? Respondé sí o no.",
                "\"sí\" para cambiarla, \"no\" para dejarla como está o \"mejor a las "
                        + exampleTime(newLocal) + "\".");
    }

    public String rescheduleDone(Business business, AppointmentResponse updated) {
        return "✅ Listo, reprogramé tu reserva: " + describeAppointment(business, updated) + ".";
    }

    public String rescheduleUnavailable(AvailabilityReason reason) {
        String question = switch (reason) {
            case OVERLAPPING -> "Ese horario ya está ocupado. ¿Qué otro horario preferís?";
            case OUTSIDE_SCHEDULE -> "Ese horario está fuera del horario de atención. ¿Qué otro preferís?";
            case IN_PAST -> "Esa hora ya pasó. ¿Qué otro horario preferís?";
            default -> "No hay disponibilidad para ese horario. ¿Qué otro preferís?";
        };
        // Al rechazar el horario se descarta también la fecha: el ejemplo debe incluir el día.
        return withExample(question, "\"mañana a las 15\"");
    }

    public String multipleEmployeesReply(Business business, List<Employee> candidates, Instant startAt) {
        ZonedDateTime local = startAt.atZone(ZoneId.of(business.getTimezone()));
        String names = joinWithAnd(candidates.stream().map(this::employeeDisplayName).toList());
        return withExample("Para " + describeDate(local) + " a las " + LOCAL_TIME_FORMATTER.format(local)
                        + " están disponibles " + names + ". ¿Con cuál prefieres reservar?",
                "\"con " + employeeDisplayName(candidates.get(0)) + "\"");
    }

    /** Nombre completo; un espacio (cancha, salón) suele no tener apellido. */
    public String employeeDisplayName(Employee employee) {
        String lastName = employee.getLastName();
        return lastName == null || lastName.isBlank()
                ? employee.getFirstName()
                : employee.getFirstName() + " " + lastName;
    }

    /**
     * Mensaje específico para cuando un horario puntual (empleado + fecha/hora ya resueltos) no
     * puede reservarse, distinguiendo el motivo real ({@link AvailabilityReason}) en vez de un
     * único texto genérico: "ocupado" (OVERLAPPING) es un mensaje distinto de "fuera de horario"
     * (OUTSIDE_SCHEDULE), que a su vez es distinto de "no realiza ese servicio"
     * (EMPLOYEE_CANNOT_PERFORM_SERVICE).
     */
    public String formatUnavailableReason(Employee employee, Service service, AvailabilityReason reason,
                                           ZonedDateTime localStart) {
        return formatUnavailableReason(null, employee, service, reason, localStart);
    }

    public String formatUnavailableReason(Business business, Employee employee, Service service,
                                           AvailabilityReason reason, ZonedDateTime localStart) {
        if (isRental(business)) {
            return rentalUnavailableReason(employee, service, reason, localStart);
        }
        String time = LOCAL_TIME_FORMATTER.format(localStart);
        String dateDesc = describeDate(localStart);
        String name = employeeDisplayName(employee);
        // Salvo que la hora ya haya pasado, la fecha se conserva y alcanza con responder otra hora.
        String example = reason == AvailabilityReason.IN_PAST
                ? "\"mañana a las 15\""
                : "\"" + exampleTime(localStart) + "\"";
        String question = switch (reason) {
            case OVERLAPPING -> name + " no está disponible " + dateDesc + " a las " + time
                    + ". ¿Querés elegir otro horario?";
            case OUTSIDE_SCHEDULE -> name + " no atiende " + dateDesc + " a las " + time
                    + ". ¿Querés ver otros horarios disponibles?";
            case EMPLOYEE_CANNOT_PERFORM_SERVICE -> name + " no realiza "
                    + (service != null ? service.getName() : "ese servicio")
                    + ". ¿Querés ver qué profesionales están disponibles para ese servicio?";
            case IN_PAST -> "Esa hora ya pasó. ¿Querés elegir otro horario?";
            case EMPLOYEE_NOT_FOUND, SERVICE_NOT_FOUND ->
                    name + " no está disponible en este momento. ¿Querés probar otro horario?";
        };
        return withExample(question, example);
    }

    /** Igual que {@link #formatUnavailableReason}, para un espacio pedido por su nombre. */
    private String rentalUnavailableReason(Employee space, Service service, AvailabilityReason reason,
                                           ZonedDateTime localStart) {
        String when = describeDate(localStart) + " a las " + LOCAL_TIME_FORMATTER.format(localStart);
        String name = employeeDisplayName(space);
        String example = reason == AvailabilityReason.IN_PAST
                ? "\"mañana a las 15\""
                : "\"" + exampleTime(localStart) + "\"";
        String question = switch (reason) {
            case OVERLAPPING -> name + " ya está reservado " + when + ". ¿Querés elegir otro horario?";
            case OUTSIDE_SCHEDULE -> name + " no está habilitado " + when
                    + ". ¿Querés ver otros horarios disponibles?";
            case EMPLOYEE_CANNOT_PERFORM_SERVICE -> name + " no se usa para "
                    + (service != null ? service.getName() : "eso")
                    + ". ¿Querés que busque otro lugar libre?";
            case IN_PAST -> "Esa hora ya pasó. ¿Querés elegir otro horario?";
            case EMPLOYEE_NOT_FOUND, SERVICE_NOT_FOUND ->
                    name + " no está disponible en este momento. ¿Querés probar otro horario?";
        };
        return withExample(question, example);
    }

    /**
     * Lista de horarios reales (ya descontando Appointments existentes y respetando la duración
     * del Service) para un único conjunto de candidatos, agrupados por día. Usado cuando solo un
     * empleado realiza el servicio consultado (o el cliente ya especificó cuál).
     *
     * @param queryLimit tope con el que se pidió la consulta de horarios. Si {@code slots} lo
     *                   alcanzó, puede haber más horarios que no se trajeron y la respuesta no
     *                   afirma que la lista esté completa.
     */
    public String formatAvailabilityList(Business business, Service service, List<Instant> slots, int queryLimit) {
        if (slots.isEmpty()) {
            return noSlotsReply(service);
        }
        ZoneId zone = ZoneId.of(business.getTimezone());
        return withExample("Claro 😊 Para " + service.getName() + " tenemos estas opciones:\n\n"
                        + formatSlotsByDay(slots, zone, slots.size() >= queryLimit) + "\n\n" + SLOT_PICK_PROMPT,
                "\"el " + exampleSlot(slots, zone) + "\"");
    }

    private String noSlotsReply(Service service) {
        return withExample("Por ahora no encontré horarios disponibles para " + service.getName()
                + ". ¿Querés que probemos otro servicio o día?", "\"el viernes\"");
    }

    /**
     * Un horario real de la lista. Se evitan las horas de 1 a 8, que obligarían a preguntar AM/PM; si
     * no hay otra, el ejemplo aclara "de la mañana".
     */
    private String exampleSlot(List<Instant> slots, ZoneId zone) {
        return slots.stream()
                .map(slot -> slot.atZone(zone))
                .filter(slot -> !isAmbiguousHour(slot))
                .findFirst()
                .map(EXAMPLE_DATE_TIME_FORMATTER::format)
                .orElseGet(() -> EXAMPLE_DATE_TIME_FORMATTER.format(slots.get(0).atZone(zone)) + " de la mañana");
    }

    private boolean isAmbiguousHour(ZonedDateTime time) {
        return time.getHour() >= 1 && time.getHour() <= 8;
    }

    /**
     * Lista de horarios reales agrupados por empleado (y, dentro de cada uno, por día). Usado
     * cuando más de un empleado realiza el servicio consultado. {@code queryLimit}: ver
     * {@link #formatAvailabilityList}; se evalúa por empleado.
     */
    public String formatEmployeeAvailability(Business business, Service service,
                                              Map<Employee, List<Instant>> slotsByEmployee, int queryLimit) {
        ZoneId zone = ZoneId.of(business.getTimezone());
        String blocks = slotsByEmployee.entrySet().stream()
                .filter(entry -> !entry.getValue().isEmpty())
                .map(entry -> employeeDisplayName(entry.getKey()) + "\n"
                        + formatSlotsByDay(entry.getValue(), zone, entry.getValue().size() >= queryLimit))
                .collect(Collectors.joining("\n\n"));
        if (blocks.isBlank()) {
            return noSlotsReply(service);
        }
        Map.Entry<Employee, List<Instant>> first = slotsByEmployee.entrySet().stream()
                .filter(entry -> !entry.getValue().isEmpty())
                .findFirst()
                .orElseThrow();
        return withExample("Para " + service.getName() + ":\n\n" + blocks + "\n\n"
                        + "¿Con quién y qué horario preferís? También podés indicarme otra hora y verifico si está disponible.",
                "\"el " + exampleSlot(first.getValue(), zone) + " con " + employeeDisplayName(first.getKey()) + "\"");
    }

    /**
     * Agrupa los slots reales, primero por día y, dentro de cada día, por franja horaria
     * (por la mañana / por la tarde) en vez de una única lista plana — puramente presentación: la
     * entrada ya viene filtrada/calculada por AppointmentService, esto solo decide cómo mostrarla.
     * Si {@code partial}, la consulta alcanzó su tope: el último día puede tener más horarios de los
     * recibidos.
     */
    private String formatSlotsByDay(List<Instant> slots, ZoneId zone, boolean partial) {
        Map<LocalDate, List<Instant>> byDate = slots.stream()
                .collect(Collectors.groupingBy(instant -> instant.atZone(zone).toLocalDate(),
                        LinkedHashMap::new, Collectors.toList()));
        LocalDate lastDate = byDate.keySet().stream().reduce((first, second) -> second).orElse(null);
        return byDate.entrySet().stream()
                .map(entry -> describeDayLabel(entry.getKey(), zone) + ":\n"
                        + formatByPeriod(entry.getValue(), zone, partial && entry.getKey().equals(lastDate)))
                .collect(Collectors.joining("\n"));
    }

    /**
     * Divide los slots (ya en orden cronológico) de un mismo día en "por la mañana" (antes de las
     * 12:00 hora local) y "por la tarde" (12:00 en adelante), omitiendo la franja que no tenga
     * horarios. Cada franja muestra como máximo {@link #MAX_SLOTS_PER_PERIOD} (los más tempranos) e
     * indica cuántos más hay. Si {@code partial}, la última franja del día puede tener más horarios
     * de los recibidos y no se afirma que esté completa.
     */
    private String formatByPeriod(List<Instant> daySlots, ZoneId zone, boolean partial) {
        List<Instant> morning = daySlots.stream()
                .filter(instant -> instant.atZone(zone).toLocalTime().isBefore(AFTERNOON_START))
                .toList();
        List<Instant> afternoon = daySlots.stream()
                .filter(instant -> !instant.atZone(zone).toLocalTime().isBefore(AFTERNOON_START))
                .toList();

        List<String> lines = new ArrayList<>();
        if (!morning.isEmpty()) {
            lines.add("• Por la mañana: " + formatTimes(morning, zone, partial && afternoon.isEmpty()));
        }
        if (!afternoon.isEmpty()) {
            lines.add("• Por la tarde: " + formatTimes(afternoon, zone, partial));
        }
        return String.join("\n", lines);
    }

    private String formatTimes(List<Instant> periodSlots, ZoneId zone, boolean mayHaveMore) {
        String shown = periodSlots.stream()
                .limit(MAX_SLOTS_PER_PERIOD)
                .map(instant -> LOCAL_TIME_FORMATTER.format(instant.atZone(zone)))
                .collect(Collectors.joining(", "));
        int hidden = periodSlots.size() - MAX_SLOTS_PER_PERIOD;
        if (hidden > 0) {
            String count = hidden == 1 ? "1 horario" : hidden + " horarios";
            return shown + (mayHaveMore ? "… y al menos " + count + " más" : "… y " + count + " más");
        }
        return mayHaveMore ? shown + "… y puede haber más horarios" : shown;
    }

    /**
     * Etiqueta del día. Hoy/mañana llevan además el día y la fecha ("Mañana (martes 28/10)") para no
     * confundirse con la franja "por la mañana"; el resto, "Jueves 29/10".
     */
    private String describeDayLabel(LocalDate date, ZoneId zone) {
        LocalDate today = LocalDate.now(zone);
        Locale es = Locale.of("es", "ES");
        String dayName = date.getDayOfWeek().getDisplayName(TextStyle.FULL, es);
        String dayAndDate = dayName + " " + DAY_MONTH_FORMATTER.format(date);
        if (date.equals(today)) {
            return "Hoy (" + dayAndDate + ")";
        }
        if (date.equals(today.plusDays(1))) {
            return "Mañana (" + dayAndDate + ")";
        }
        return dayAndDate.substring(0, 1).toUpperCase(es) + dayAndDate.substring(1);
    }

    /** Respuesta directa de sí/no para una consulta puntual de disponibilidad (intent CHECK_AVAILABILITY). */
    public String availabilityAnswer(Employee employee, boolean available, ZonedDateTime localStart, String serviceName) {
        return availabilityAnswer(null, employee, available, localStart, serviceName);
    }

    public String availabilityAnswer(Business business, Employee employee, boolean available,
                                     ZonedDateTime localStart, String serviceName) {
        String time = LOCAL_TIME_FORMATTER.format(localStart);
        String serviceSuffix = serviceName != null ? " para " + serviceName : "";
        if (isRental(business)) {
            String name = employeeDisplayName(employee);
            return available
                    ? withExample("Sí, " + name + " está libre " + describeDate(localStart) + " a las " + time
                            + serviceSuffix + ". ¿Quieres reservar?", "\"sí\" para reservar o \"no\" para descartarlo.")
                    : withExample(name + " no está libre a las " + time + ". ¿Quieres que te muestre otro horario?",
                            "\"a las " + exampleTime(localStart) + "\"");
        }
        if (available) {
            return withExample("Sí, " + employee.getFirstName() + " está disponible " + describeDate(localStart)
                    + " a las " + time + serviceSuffix + ". ¿Quieres reservar?",
                    "\"sí\" para reservar o \"no\" para descartarlo.");
        }
        return withExample(employee.getFirstName() + " no está disponible a las " + time
                + ". ¿Quieres que te muestre otro horario?", "\"a las " + exampleTime(localStart) + "\"");
    }

    /** Ningún profesional habilitado está libre en ese horario puntual. */
    public String noAvailabilityAt(ZonedDateTime localStart) {
        return withExample("No hay disponibilidad " + describeDate(localStart) + " a las "
                + LOCAL_TIME_FORMATTER.format(localStart) + ". ¿Querés probar otro horario?",
                "\"" + exampleTime(localStart) + "\"");
    }

    public String describeDate(ZonedDateTime localStart) {
        return describeDateOnly(localStart.toLocalDate(), localStart.getZone());
    }

    public String describeDateOnly(LocalDate date, ZoneId zone) {
        LocalDate today = LocalDate.now(zone);
        if (date.equals(today)) {
            return "hoy";
        }
        if (date.equals(today.plusDays(1))) {
            return "mañana";
        }
        return "el " + LOCAL_DATE_FORMATTER.format(date.atStartOfDay(zone));
    }

    private String joinWithAnd(List<String> items) {
        if (items.size() <= 1) {
            return items.isEmpty() ? "" : items.get(0);
        }
        return String.join(", ", items.subList(0, items.size() - 1)) + " y " + items.get(items.size() - 1);
    }

    private String firstNameOf(String fullName) {
        if (fullName == null || fullName.isBlank()) {
            return null;
        }
        return fullName.trim().split("\\s+", 2)[0];
    }

}
