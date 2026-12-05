package com.victor.appointmentmanager.api.modules.ai.format;

import com.victor.appointmentmanager.api.modules.employees.entity.Employee;
import com.victor.appointmentmanager.api.modules.services.entity.Service;
import com.victor.appointmentmanager.api.shared.entity.Business;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Formato de disponibilidad agrupado por franja (Mañana/Tarde) dentro de cada día. La entrada de
 * estos tests siempre son horarios ya "reales" (como si vinieran de AppointmentService): el
 * formatter nunca decide disponibilidad, solo cómo mostrarla.
 */
class ConversationReplyFormatterTest {

    private static final ZoneId ZONE = ZoneId.of("America/Asuncion");

    private final ConversationReplyFormatter formatter = new ConversationReplyFormatter(new GuaraniAmountFormatter());
    private Business business;
    private Service corteBarba;
    private Employee juan;
    private Employee victor;
    private LocalDate day;

    @BeforeEach
    void setUp() {
        business = new Business();
        business.setId(1L);
        business.setName("Peluquería Elegance");
        business.setTimezone(ZONE.getId());

        corteBarba = new Service();
        corteBarba.setId(6L);
        corteBarba.setName("Corte Barba");
        corteBarba.setPrice(new BigDecimal("45000"));
        corteBarba.setDurationMinutes(30);
        corteBarba.setBusiness(business);

        juan = new Employee();
        juan.setId(3L);
        juan.setFirstName("Juan");
        juan.setLastName("Gómez");
        juan.setBusiness(business);

        victor = new Employee();
        victor.setId(7L);
        victor.setFirstName("Victor");
        victor.setLastName("Chamorro");
        victor.setBusiness(business);

        // Un día que nunca es "hoy" ni "mañana" en el momento de correr el test, para que
        // describeDayLabel no interfiera con las aserciones (no nos interesa qué texto de día usa,
        // solo la agrupación Mañana/Tarde).
        day = LocalDate.now(ZONE).plusDays(10);
    }

    private Instant at(LocalTime time) {
        return ZonedDateTime.of(day, time, ZONE).toInstant();
    }

    // ---------------------------------------------------------------------------------------
    // Alquiler de espacios
    // ---------------------------------------------------------------------------------------

    private Employee court(String name) {
        Employee court = new Employee();
        court.setId(20L);
        court.setFirstName(name);
        court.setBusiness(business);
        return court;
    }

    @Test
    void spaceRentalWordingNamesTheSpaceInsteadOfAProfessional() {
        business.setBusinessType(com.victor.appointmentmanager.api.shared.enums.BusinessType.SPACE_RENTAL);
        Service voley = new Service();
        voley.setId(9L);
        voley.setName("Cancha de vóley");
        voley.setPrice(new BigDecimal("120000"));
        voley.setDurationMinutes(60);
        Instant startAt = ZonedDateTime.of(LocalDate.now(ZONE).plusDays(1), LocalTime.of(15, 0), ZONE).toInstant();

        assertThat(formatter.serviceList(business, List.of(voley)))
                .contains("Estos son nuestros espacios").contains("1. Cancha de vóley — Gs. 120.000 por hora");
        assertThat(formatter.confirmationQuestion(business, voley, court("Cancha 2"), startAt, 3))
                .startsWith("Tenemos lugar para Cancha de vóley mañana de 15:00 a 18:00 en Cancha 2 (3 horas) por Gs. 360.000")
                .doesNotContain("null").doesNotContain("está disponible");

        var booked = new com.victor.appointmentmanager.api.modules.appointments.dto.response.AppointmentResponse();
        booked.setStartAt(startAt);
        booked.setEndAt(startAt.plusSeconds(3 * 3600));
        booked.setTotalPrice(new BigDecimal("360000"));
        booked.setServiceName("Cancha de vóley");
        booked.setEmployeeName("Cancha 2");
        booked.setCustomerName("Ana López");
        assertThat(formatter.confirmationReply(business, booked))
                .isEqualTo("✅ Listo, Ana. Tu reserva de Cancha de vóley en Cancha 2 quedó confirmada para mañana de 15:00 a 18:00. Total: Gs. 360.000.");
        assertThat(formatter.cancelQuestion(business, booked)).contains("Cancha de vóley en Cancha 2 mañana de 15:00 a 18:00");
        assertThat(formatter.askUnits(voley, 6)).contains("¿Por cuántas horas?").contains("Gs. 120.000")
                .contains("Por ejemplo: \"2\" o \"2 horas\"");
    }

    @Test
    void aResourceWithoutLastNameIsShownByItsNameOnly() {
        assertThat(formatter.employeeDisplayName(court("Salón principal"))).isEqualTo("Salón principal");
        assertThat(formatter.employeeDisplayName(juan)).isEqualTo("Juan Gómez");
    }

    @Test
    void durationsAreWrittenForPeople() {
        assertThat(ConversationReplyFormatter.durationText(60)).isEqualTo("1 hora");
        assertThat(ConversationReplyFormatter.durationText(120)).isEqualTo("2 horas");
        assertThat(ConversationReplyFormatter.durationText(90)).isEqualTo("1 h 30 min");
        assertThat(ConversationReplyFormatter.durationText(45)).isEqualTo("45 min");
    }

    // Caso 1 del enunciado: mañana y tarde en el mismo día.
    @Test
    void groupsMorningAndAfternoonSlotsIntoSeparateBullets() {
        List<Instant> slots = List.of(
                at(LocalTime.of(8, 0)), at(LocalTime.of(8, 30)), at(LocalTime.of(10, 0)),
                at(LocalTime.of(14, 0)), at(LocalTime.of(14, 30)), at(LocalTime.of(16, 0)));

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 100);

        assertThat(reply).contains("• Por la mañana: 08:00, 08:30, 10:00");
        assertThat(reply).contains("• Por la tarde: 14:00, 14:30, 16:00");
        // Mañana antes que Tarde en el texto.
        assertThat(reply.indexOf("Por la mañana:")).isLessThan(reply.indexOf("Por la tarde:"));
    }

    // Caso 2: solo mañana -> no debe aparecer la franja Tarde.
    @Test
    void morningOnlySlotsOmitAfternoonBullet() {
        List<Instant> slots = List.of(
                at(LocalTime.of(8, 0)), at(LocalTime.of(9, 0)), at(LocalTime.of(10, 30)));

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 100);

        assertThat(reply).contains("• Por la mañana: 08:00, 09:00, 10:30");
        assertThat(reply).doesNotContain("Por la tarde");
    }

    // Caso 3: solo tarde -> no debe aparecer la franja Mañana.
    @Test
    void afternoonOnlySlotsOmitMorningBullet() {
        List<Instant> slots = List.of(
                at(LocalTime.of(13, 0)), at(LocalTime.of(14, 30)), at(LocalTime.of(17, 0)));

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 100);

        assertThat(reply).contains("• Por la tarde: 13:00, 14:30, 17:00");
        assertThat(reply).doesNotContain("Por la mañana");
    }

    @Test
    void chronologicalOrderIsPreservedWithinEachPeriod() {
        List<Instant> slots = List.of(
                at(LocalTime.of(9, 0)), at(LocalTime.of(8, 0)), at(LocalTime.of(11, 30)));

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 100);

        // Se conserva el orden de la lista de entrada (que AppointmentService ya entrega
        // cronológicamente); el formatter no reordena por su cuenta.
        assertThat(reply).contains("• Por la mañana: 09:00, 08:00, 11:30");
    }

    @Test
    void noonIsClassifiedAsAfternoonNotMorning() {
        Instant justBeforeNoon = at(LocalTime.NOON).minusSeconds(1);
        Instant exactlyNoon = at(LocalTime.NOON);

        String reply = formatter.formatAvailabilityList(business, corteBarba, List.of(justBeforeNoon, exactlyNoon), 100);

        assertThat(reply).contains("• Por la mañana: 11:59");
        assertThat(reply).contains("• Por la tarde: 12:00");
    }

    @Test
    void groupingUsesBusinessTimezoneNotUtc() {
        // "America/Asuncion" está siempre detrás de UTC (UTC-3 o UTC-4 según la ley vigente al
        // momento). Las 20:00 UTC caen entre las 16:00 y las 17:00 locales en cualquiera de los dos
        // casos: siempre después del mediodía (Tarde), nunca antes (Mañana), sin importar en qué
        // zona corra la JVM del test ni el offset exacto vigente.
        Instant utcAfternoonForAsuncion = ZonedDateTime.of(day, LocalTime.of(20, 0), ZoneId.of("UTC")).toInstant();

        String reply = formatter.formatAvailabilityList(business, corteBarba, List.of(utcAfternoonForAsuncion), 100);

        assertThat(reply).contains("Por la tarde:");
        assertThat(reply).doesNotContain("Por la mañana:");
    }

    @Test
    void sixSlotsAreAllShownWithoutAnyMoreNotice() {
        List<Instant> slots = slotsFrom(LocalTime.of(8, 0), 6);

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 100);

        assertThat(reply).contains("• Por la mañana: 08:00, 08:30, 09:00, 09:30, 10:00, 10:30");
        assertThat(reply).doesNotContain("más").doesNotContain("…");
    }

    // Caso reportado en GS-BOT-007: un profesional hasta las 12:00 tiene 8 arranques de 30 min.
    @Test
    void eightSlotsAreAllShownWithoutAnyMoreNotice() {
        List<Instant> slots = slotsFrom(LocalTime.of(8, 0), 8);

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 100);

        assertThat(reply).contains("• Por la mañana: 08:00, 08:30, 09:00, 09:30, 10:00, 10:30, 11:00, 11:30");
        assertThat(reply).doesNotContain("más").doesNotContain("…");
    }

    @Test
    void moreThanEightSlotsShowTheFirstEightAndTheRealRemainingCount() {
        List<Instant> slots = slotsFrom(LocalTime.of(6, 0), 12); // 06:00 .. 11:30, todos de mañana

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 100);

        assertThat(reply).contains("• Por la mañana: 06:00, 06:30, 07:00, 07:30, 08:00, 08:30, 09:00, 09:30… y 4 horarios más");
        assertThat(reply).doesNotContain("10:00").doesNotContain("al menos");
    }

    @Test
    void morningAndAfternoonAreCappedIndependently() {
        List<Instant> slots = slotsFrom(LocalTime.of(8, 0), 11); // 8 de mañana + 12:00, 12:30, 13:00

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 100);

        assertThat(reply).contains("• Por la mañana: 08:00, 08:30, 09:00, 09:30, 10:00, 10:30, 11:00, 11:30\n");
        assertThat(reply).contains("• Por la tarde: 12:00, 12:30, 13:00");
        assertThat(reply).doesNotContain("más horarios").doesNotContain("…");
    }

    @Test
    void singularRemainingSlotSaysHorarioNotHorarios() {
        String reply = formatter.formatAvailabilityList(business, corteBarba, slotsFrom(LocalTime.of(6, 0), 9), 100);

        assertThat(reply).contains("… y 1 horario más");
    }

    @Test
    void reachingTheQueryLimitNeverClaimsTheListIsComplete() {
        List<Instant> slots = slotsFrom(LocalTime.of(8, 0), 6);

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 6);

        assertThat(reply).contains("10:30… y puede haber más horarios");
    }

    @Test
    void partialListWithHiddenSlotsSaysAtLeast() {
        List<Instant> slots = slotsFrom(LocalTime.of(6, 0), 10);

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 10);

        assertThat(reply).contains("… y al menos 2 horarios más");
    }

    @Test
    void onlyTheLastDayOfAPartialListIsMarkedAsPossiblyIncomplete() {
        List<Instant> slots = List.of(
                at(LocalTime.of(9, 0)),
                ZonedDateTime.of(day.plusDays(1), LocalTime.of(9, 0), ZONE).toInstant());

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 2);

        assertThat(reply).contains("09:00\n").containsOnlyOnce("puede haber más horarios");
    }

    @Test
    void dayLabelAndPeriodLabelAreNeverTheSameWord() {
        LocalDate tomorrow = LocalDate.now(ZONE).plusDays(1);
        List<Instant> slots = List.of(
                ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), ZONE).toInstant(),
                ZonedDateTime.of(tomorrow, LocalTime.of(15, 0), ZONE).toInstant());

        String reply = formatter.formatAvailabilityList(business, corteBarba, slots, 100);

        assertThat(reply).contains("Mañana (").contains("• Por la mañana: 08:00").contains("• Por la tarde: 15:00");
        assertThat(reply).doesNotContain("Mañana: Mañana").doesNotContain("• Mañana");
        assertThat(reply).containsOnlyOnce("Mañana (");
    }

    @Test
    void replyEndsInvitingToPickOrProposeAnotherHour() {
        String single = formatter.formatAvailabilityList(business, corteBarba, slotsFrom(LocalTime.of(8, 0), 2), 100);
        Map<Employee, List<Instant>> byEmployee = new LinkedHashMap<>();
        byEmployee.put(juan, slotsFrom(LocalTime.of(8, 0), 2));
        byEmployee.put(victor, slotsFrom(LocalTime.of(9, 0), 2));
        String multiple = formatter.formatEmployeeAvailability(business, corteBarba, byEmployee, 100);

        assertThat(single).contains("También podés indicarme otra hora y verifico si está disponible.")
                .containsPattern("Por ejemplo: \"el \\d{1,2} de \\p{L}+ a las 08:00 de la mañana\"$");
        assertThat(multiple).contains("También podés indicarme otra hora y verifico si está disponible.")
                .containsPattern("Por ejemplo: \"el \\d{1,2} de \\p{L}+ a las 08:00 de la mañana con Juan Gómez\"$");
    }

    @Test
    void slotExamplePrefersAnHourThatNeedsNoMorningOrAfternoonClarification() {
        String reply = formatter.formatAvailabilityList(business, corteBarba, slotsFrom(LocalTime.of(8, 0), 4), 100);

        assertThat(reply).endsWith("a las 09:00\"");
    }

    @Test
    void eachEmployeeIsMarkedPartialIndependently() {
        Map<Employee, List<Instant>> byEmployee = new LinkedHashMap<>();
        byEmployee.put(juan, slotsFrom(LocalTime.of(8, 0), 3));   // alcanza el tope de 3
        byEmployee.put(victor, slotsFrom(LocalTime.of(8, 0), 2)); // no lo alcanza
        String reply = formatter.formatEmployeeAvailability(business, corteBarba, byEmployee, 3);

        assertThat(reply).containsOnlyOnce("puede haber más horarios");
        assertThat(reply.indexOf("puede haber más horarios")).isLessThan(reply.indexOf("Victor Chamorro"));
    }

    /** {@code count} horarios consecutivos de 30 minutos desde {@code start} en el día de prueba. */
    private List<Instant> slotsFrom(LocalTime start, int count) {
        List<Instant> result = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            result.add(at(start.plusMinutes(30L * i)));
        }
        return result;
    }

    @Test
    void multipleEmployeesEachGetTheirOwnMorningAfternoonGrouping() {
        Map<Employee, List<Instant>> slotsByEmployee = new LinkedHashMap<>();
        slotsByEmployee.put(juan, List.of(at(LocalTime.of(10, 0)), at(LocalTime.of(15, 0))));
        slotsByEmployee.put(victor, List.of(at(LocalTime.of(9, 0))));

        String reply = formatter.formatEmployeeAvailability(business, corteBarba, slotsByEmployee, 100);

        assertThat(reply).contains("Juan Gómez");
        assertThat(reply).contains("Victor Chamorro");
        assertThat(reply).contains("• Por la mañana: 10:00");
        assertThat(reply).contains("• Por la tarde: 15:00");
        assertThat(reply).contains("• Por la mañana: 09:00");
    }

    @Test
    void confirmationQuestionKeepsTheDetailsAndEndsAskingForYesOrNo() {
        LocalDate tomorrow = LocalDate.now(ZONE).plusDays(1);
        Instant startAt = ZonedDateTime.of(tomorrow, LocalTime.of(10, 0), ZONE).toInstant();

        String reply = formatter.confirmationQuestion(business, corteBarba, juan, startAt);

        String expectedDetails = "Juan Gómez está disponible mañana a las 10:00 para Corte Barba por "
                + new GuaraniAmountFormatter().format(corteBarba.getPrice()) + ". ¿Confirmás?";
        assertThat(reply).isEqualTo(expectedDetails + "\n\nRespondé con Sí o No."
                + "\n\nPor ejemplo: \"sí\" para reservar, \"no\" para cancelar o \"mejor a las 15:00\" para cambiar la hora.");
    }

    @Test
    void emptySlotListStillRepliesWithNoAvailabilityMessage() {
        String reply = formatter.formatAvailabilityList(business, corteBarba, List.of(), 100);

        assertThat(reply).contains("no encontré horarios disponibles");
        assertThat(reply).doesNotContain("•");
    }

}
