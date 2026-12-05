package com.victor.appointmentmanager.api.modules.ai.service.impl;

import com.victor.appointmentmanager.api.common.exception.BusinessException;
import com.victor.appointmentmanager.api.modules.ai.client.AiProvider;
import com.victor.appointmentmanager.api.modules.ai.datetime.BusinessDateTimeResolver;
import com.victor.appointmentmanager.api.modules.ai.dto.request.ConversationRequest;
import com.victor.appointmentmanager.api.modules.ai.dto.response.ConversationResponse;
import com.victor.appointmentmanager.api.modules.ai.entity.ConversationState;
import com.victor.appointmentmanager.api.modules.ai.enums.ConversationIntent;
import com.victor.appointmentmanager.api.modules.ai.enums.ConversationStage;
import com.victor.appointmentmanager.api.modules.ai.format.ConversationReplyFormatter;
import com.victor.appointmentmanager.api.modules.ai.format.GuaraniAmountFormatter;
import com.victor.appointmentmanager.api.modules.ai.prompt.SystemPromptBuilder;
import com.victor.appointmentmanager.api.modules.ai.repository.ConversationStateRepository;
import com.victor.appointmentmanager.api.modules.appointments.dto.request.CreateAppointmentRequest;
import com.victor.appointmentmanager.api.modules.appointments.dto.response.AppointmentResponse;
import com.victor.appointmentmanager.api.modules.appointments.enums.AppointmentStatus;
import com.victor.appointmentmanager.api.modules.appointments.exception.AppointmentNotFoundException;
import com.victor.appointmentmanager.api.modules.appointments.exception.AppointmentNotModifiableException;
import com.victor.appointmentmanager.api.modules.appointments.service.AppointmentService;
import com.victor.appointmentmanager.api.modules.appointments.service.AvailabilityCheck;
import com.victor.appointmentmanager.api.modules.appointments.service.AvailabilityReason;
import com.victor.appointmentmanager.api.modules.customers.entity.Customer;
import com.victor.appointmentmanager.api.modules.customers.repository.CustomerRepository;
import com.victor.appointmentmanager.api.modules.employees.entity.Employee;
import com.victor.appointmentmanager.api.modules.employees.repository.EmployeeRepository;
import com.victor.appointmentmanager.api.modules.schedule.entity.Schedule;
import com.victor.appointmentmanager.api.modules.schedule.repository.ScheduleRepository;
import com.victor.appointmentmanager.api.modules.services.entity.Service;
import com.victor.appointmentmanager.api.modules.services.repository.ServiceRepository;
import com.victor.appointmentmanager.api.security.CurrentUserProvider;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ConversationServiceImplTest {

    @Mock
    private AiProvider aiProvider;

    @Mock
    private SystemPromptBuilder systemPromptBuilder;

    @Mock
    private BusinessRepository businessRepository;

    @Mock
    private ServiceRepository serviceRepository;

    @Mock
    private EmployeeRepository employeeRepository;

    @Mock
    private ScheduleRepository scheduleRepository;

    @Mock
    private AppointmentService appointmentService;

    @Mock
    private CurrentUserProvider currentUserProvider;

    @Mock
    private ConversationStateRepository conversationStateRepository;

    @Mock
    private CustomerRepository customerRepository;

    @Spy
    private BusinessDateTimeResolver businessDateTimeResolver = new BusinessDateTimeResolver();

    private ConversationServiceImpl conversationService;
    private Business business;

    private final Map<String, ConversationState> statesByKey = new HashMap<>();
    private final Map<String, Customer> customersByPhone = new HashMap<>();
    private long nextCustomerId = 100L;

    @BeforeEach
    void setUp() {
        business = new Business();
        business.setId(1L);
        business.setName("Peluquería Elegance");
        business.setTimezone("America/Asuncion");

        lenient().when(businessRepository.findByIdAndActiveTrue(1L)).thenReturn(Optional.of(business));
        lenient().when(systemPromptBuilder.build(anyString())).thenReturn("system prompt");
        lenient().when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(Page.empty());
        lenient().when(employeeRepository.findByBusinessIdAndFirstNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(Page.empty());
        lenient().when(scheduleRepository.findActiveByBusiness(1L, null, null)).thenReturn(List.of());
        // Por defecto, cualquier empleado se considera disponible todo el día: los tests que
        // necesiten simular horario limitado u ocupado lo sobreescriben explícitamente.
        Schedule openAllDay = new Schedule();
        openAllDay.setStartTime(LocalTime.of(0, 0));
        openAllDay.setEndTime(LocalTime.of(23, 59));
        lenient().when(scheduleRepository.findByEmployeeIdAndDayOfWeekAndActiveTrueOrderByStartTimeAsc(
                        anyLong(), any(DayOfWeek.class)))
                .thenReturn(List.of(openAllDay));
        // Única fuente de verdad de disponibilidad: por defecto cualquier empleado se considera
        // disponible (equivalente al "horario abierto todo el día" que antes simulaba el stub de
        // arriba). Los tests que necesiten simular indisponibilidad lo sobreescriben explícitamente
        // para el businessId/employeeId que corresponda.
        lenient().when(appointmentService.isAvailable(anyLong(), anyLong(), nullable(Long.class), any(Instant.class)))
                .thenReturn(true);
        // Mismo default "disponible" para la variante con motivo detallado (AJUSTE 6/7): los tests
        // que necesiten un motivo específico (ocupado, fuera de horario, no realiza el servicio) lo
        // sobreescriben explícitamente.
        lenient().when(appointmentService.checkAvailability(anyLong(), anyLong(), nullable(Long.class), any(Instant.class)))
                .thenReturn(AvailabilityCheck.AVAILABLE);
        // Sin horarios reales por defecto: los tests de listado de disponibilidad (AJUSTE 1/8/9)
        // stubean explícitamente los slots esperados.
        lenient().when(appointmentService.findAvailableSlots(anyLong(), anyLong(), anyLong(), any(LocalDate.class), anyInt()))
                .thenReturn(List.of());

        lenient().when(conversationStateRepository.findByBusinessIdAndCustomerPhone(anyLong(), anyString()))
                .thenAnswer(inv -> Optional.ofNullable(statesByKey.get(key(inv.getArgument(0), inv.getArgument(1)))));
        lenient().when(conversationStateRepository.save(any(ConversationState.class))).thenAnswer(inv -> {
            ConversationState state = inv.getArgument(0);
            statesByKey.put(key(state.getBusinessId(), state.getCustomerPhone()), state);
            return state;
        });

        lenient().when(customerRepository.findByBusinessIdAndPhoneAndActiveTrue(anyLong(), anyString()))
                .thenAnswer(inv -> Optional.ofNullable(customersByPhone.get(inv.getArgument(1))));
        lenient().when(customerRepository.findByBusinessIdAndPhone(anyLong(), anyString()))
                .thenAnswer(inv -> Optional.ofNullable(customersByPhone.get(inv.getArgument(1))));
        lenient().when(customerRepository.save(any(Customer.class))).thenAnswer(inv -> {
            Customer customer = inv.getArgument(0);
            if (customer.getId() == null) {
                customer.setId(nextCustomerId++);
            }
            customersByPhone.put(customer.getPhone(), customer);
            return customer;
        });

        // GS-DELETE-002: ConversationStateStore#save revalida bajo FOR SHARE que el cliente vinculado siga
        // existiendo; el doble de pruebas lo resuelve contra el mismo mapa que simula la tabla customers.
        lenient().when(customerRepository.findByIdAndBusinessIdForShare(anyLong(), anyLong()))
                .thenAnswer(inv -> customersByPhone.values().stream()
                        .filter(customer -> inv.getArgument(0).equals(customer.getId()))
                        .findFirst());

        ConversationStateStore conversationStateStore =
                new ConversationStateStore(conversationStateRepository, customerRepository, 30L);
        CustomerIdentityResolver customerIdentityResolver = new CustomerIdentityResolver(customerRepository);
        ConfirmationClassifier confirmationClassifier = new ConfirmationClassifier();
        GuaraniAmountFormatter guaraniAmountFormatter = new GuaraniAmountFormatter();
        ConversationReplyFormatter replyFormatter = new ConversationReplyFormatter(guaraniAmountFormatter);

        conversationService = new ConversationServiceImpl(aiProvider, systemPromptBuilder, businessRepository,
                serviceRepository, employeeRepository, scheduleRepository, appointmentService,
                currentUserProvider, businessDateTimeResolver, conversationStateStore, customerIdentityResolver,
                confirmationClassifier, replyFormatter, guaraniAmountFormatter);
    }

    private static String key(Long businessId, String phone) {
        return businessId + ":" + phone;
    }

    /**
     * Simula que pasó tiempo desde el último turno, retrocediendo {@code updatedAt} del estado
     * persistido. En una app real ese campo lo actualiza Hibernate auditing en cada
     * {@code save()}; en estos tests unitarios (sin contexto JPA) hay que fijarlo a mano para
     * poder probar la política de expiración de {@code ConversationStateStore}.
     */
    private void backdateState(Long businessId, String phone, Duration ago) {
        ConversationState state = statesByKey.get(key(businessId, phone));
        state.setUpdatedAt(Instant.now().minus(ago));
    }

    private void stubAi(String userMessage, String rawResponse) {
        when(aiProvider.generateResponse(anyString(), eq(userMessage))).thenReturn(rawResponse);
    }

    private Customer existingCustomer(String phone, String firstName) {
        Customer customer = new Customer();
        customer.setId(nextCustomerId++);
        customer.setBusiness(business);
        customer.setFirstName(firstName);
        customer.setPhone(phone);
        customersByPhone.put(phone, customer);
        return customer;
    }

    private Service service(Long id, String name, BigDecimal price) {
        Service service = new Service();
        service.setId(id);
        service.setName(name);
        service.setPrice(price);
        service.setDurationMinutes(30);
        service.setBusiness(business);
        return service;
    }

    private Employee employee(Long id, String firstName, String lastName, Service... services) {
        Employee employee = new Employee();
        employee.setId(id);
        employee.setFirstName(firstName);
        employee.setLastName(lastName);
        employee.setBusiness(business);
        employee.setServices(new HashSet<>(List.of(services)));
        return employee;
    }

    private void stubServiceLookup(String name, Service service) {
        lenient().when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(name), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(service)));
        lenient().when(serviceRepository.findByIdAndBusinessIdAndActiveTrue(service.getId(), 1L))
                .thenReturn(Optional.of(service));
    }

    private void stubEmployeeListing(Employee... employees) {
        lenient().when(employeeRepository.findByBusinessIdAndFirstNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(employees)));
        for (Employee employee : employees) {
            lenient().when(employeeRepository.findByIdAndBusinessIdAndActiveTrue(employee.getId(), 1L))
                    .thenReturn(Optional.of(employee));
            lenient().when(employeeRepository.findByBusinessIdAndFirstNameContainingIgnoreCaseAndActiveTrue(
                            eq(1L), eq(employee.getFirstName()), any(Pageable.class)))
                    .thenReturn(new PageImpl<>(List.of(employee)));
        }
    }

    private void stubFullDaySchedule(Employee employee) {
        Schedule schedule = new Schedule();
        schedule.setStartTime(LocalTime.of(0, 0));
        schedule.setEndTime(LocalTime.of(23, 59));
        lenient().when(scheduleRepository.findByEmployeeIdAndDayOfWeekAndActiveTrueOrderByStartTimeAsc(
                        eq(employee.getId()), any(DayOfWeek.class)))
                .thenReturn(List.of(schedule));
    }

    /** Lleva la conversación hasta AWAITING_CONFIRMATION con un único empleado habilitado. */
    private void proposeCorteBooking(String phone, Service corte, Employee juan) {
        existingCustomer(phone, "Cristian");
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(juan);
        stubAi("Quiero un corte mañana a las 14",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: mañana a las 14\n"
                        + "CONFIDENCE: 0.9\nREPLY: no importa");

        ConversationResponse proposal = conversationService.processChannelConversation(
                1L, phone, "Quiero un corte mañana a las 14");

        assertThat(proposal.getReply()).contains("¿Confirmás?");
        assertThat(proposal.getAppointmentId()).isNull();
    }

    // ---------------------------------------------------------------------------------------
    // Entry points (comportamiento heredado, sin cambios)
    // ---------------------------------------------------------------------------------------

    @Test
    void processAuthenticatedConversationDerivesBusinessIdFromJwt() {
        when(currentUserProvider.getCurrentBusinessId()).thenReturn(1L);
        existingCustomer("595981000000", "Ana");
        stubAi("Hola", "INTENT: GREETING\nCONFIDENCE: 0.95\nREPLY: ¿En qué puedo ayudarte?");

        ConversationRequest request = new ConversationRequest();
        request.setCustomerPhone("595981000000");
        request.setMessage("Hola");

        ConversationResponse result = conversationService.processAuthenticatedConversation(request);

        assertThat(result.getIntent()).isEqualTo(ConversationIntent.GREETING);
        assertThat(result.getAppointmentId()).isNull();
        verify(businessRepository).findByIdAndActiveTrue(1L);
    }

    @Test
    void processChannelConversationUsesExplicitBusinessIdNotJwt() {
        existingCustomer("595981000000", "Ana");
        stubAi("Hola", "INTENT: GREETING\nCONFIDENCE: 0.95\nREPLY: ¡Hola!");

        conversationService.processChannelConversation(1L, "595981000000", "Hola");

        verify(businessRepository).findByIdAndActiveTrue(1L);
        verify(currentUserProvider, never()).getCurrentBusinessId();
    }

    // ---------------------------------------------------------------------------------------
    // AJUSTE 1: listado de servicios
    // ---------------------------------------------------------------------------------------

    @Test
    void serviceListIntentRepliesWithBulletListFormattedInGuaranies() {
        existingCustomer("+595981000001", "Cristian");
        Service corte = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service color = service(5L, "Coloración", new BigDecimal("150000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(corte, color)));
        stubAi("¿Qué servicios ofrecen?", "INTENT: LIST_SERVICES\nCONFIDENCE: 0.9\nREPLY: no importa");

        ConversationResponse result = conversationService.processChannelConversation(
                1L, "+595981000001", "¿Qué servicios ofrecen?");

        assertThat(result.getIntent()).isEqualTo(ConversationIntent.LIST_SERVICES);
        assertThat(result.getReply()).contains("2. Corte Premium — Gs. 65.000");
        assertThat(result.getReply()).contains("1. Coloración — Gs. 150.000");
        assertThat(result.getReply()).doesNotContain("$");
    }

    // ---------------------------------------------------------------------------------------
    // Customer no es prerequisito para conversar: se identifica (y crea, si hace falta) recién
    // al confirmar, nunca antes. sender_phone es la única fuente de verdad para el teléfono.
    // ---------------------------------------------------------------------------------------

    @Test
    void newCustomerIsNeverAskedForPhoneAndConfirmsBeforeCreatingCustomerFromSenderPhone() {
        String phone = "+595987000001";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(juan);
        stubAi("Quiero un corte mañana a las 14",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: mañana a las 14\n"
                        + "CONFIDENCE: 0.9\nREPLY: no importa");

        ConversationResponse proposal = conversationService.processChannelConversation(
                1L, phone, "Quiero un corte mañana a las 14");
        assertThat(proposal.getReply()).contains("¿Confirmás?");
        assertThat(customersByPhone).doesNotContainKey(phone);

        ConversationResponse afterYes = conversationService.processChannelConversation(1L, phone, "Sí");
        assertThat(afterYes.getReply().toLowerCase()).doesNotContain("teléfono").doesNotContain("telefono");
        assertThat(afterYes.getReply()).contains("¿Cuál es tu nombre?");
        assertThat(afterYes.getAppointmentId()).isNull();
        assertThat(customersByPhone).doesNotContainKey(phone);

        AppointmentResponse response = new AppointmentResponse();
        response.setId(900L);
        response.setServiceName("Corte");
        response.setEmployeeName("Juan Gómez");
        response.setCustomerName("María López");
        response.setStartAt(Instant.now().plus(1, ChronoUnit.DAYS));
        when(appointmentService.create(eq(1L), any())).thenReturn(response);

        ConversationResponse afterName = conversationService.processChannelConversation(1L, phone, "María López");

        // El "sí" anterior sigue siendo válido: no se vuelve a pedir confirmación.
        assertThat(afterName.getReply()).doesNotContain("¿Confirmás?");
        assertThat(afterName.getAppointmentId()).isEqualTo(900L);
        assertThat(customersByPhone).containsKey(phone);
        Customer created = customersByPhone.get(phone);
        assertThat(created.getPhone()).isEqualTo(phone);
        assertThat(created.getFirstName()).isEqualTo("María");
        assertThat(created.getLastName()).isEqualTo("López");
    }

    @Test
    void existingCustomerIsNeverAskedForNameOrPhoneAgain() {
        String phone = "+595981222333";
        existingCustomer(phone, "Cristian");
        stubAi("Quiero reservar un turno mañana",
                "INTENT: BOOK_APPOINTMENT\nSTART_AT: mañana\nCONFIDENCE: 0.7\nREPLY: no importa");

        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero reservar un turno mañana");

        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(result.getReply().toLowerCase()).doesNotContain("teléfono").doesNotContain("telefono");
    }

    // ---------------------------------------------------------------------------------------
    // Corrección: "sender_phone desconocido" no implica "identificar al Customer ya mismo".
    // Solo las intenciones que realmente lo requieren (reservar/reprogramar/cancelar) piden
    // nombre; una consulta informativa o un saludo se responden sin crear ni pedir Customer.
    // ---------------------------------------------------------------------------------------

    @Test
    void unknownNumberGreetingDoesNotAskForNameNorCreatesCustomer() {
        String phone = "+595987111001";
        stubAi("Hola", "INTENT: GREETING\nCONFIDENCE: 0.9\n"
                + "REPLY: ¿Te ayudo a reservar un turno o necesitas información sobre nuestros servicios?");

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Hola");

        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(result.getReply()).contains("Peluquería Elegance");
        assertThat(customersByPhone).doesNotContainKey(phone);
    }

    @Test
    void unknownNumberServiceQueryRespondsWithoutAskingIdentityOrCreatingCustomer() {
        String phone = "+595987111002";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(corte)));
        stubAi("¿Qué servicios ofrecen?", "INTENT: LIST_SERVICES\nCONFIDENCE: 0.9\nREPLY: no importa");

        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "¿Qué servicios ofrecen?");

        assertThat(result.getReply()).contains("Corte");
        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(customersByPhone).doesNotContainKey(phone);
    }

    @Test
    void unknownNumberGeneralAvailabilityQueryDoesNotAskForIdentityOrCreateCustomer() {
        String phone = "+595987111005";
        stubAi("¿Tienen lugar mañana?",
                "INTENT: CHECK_AVAILABILITY\nCONFIDENCE: 0.7\nREPLY: Sí, tenemos varios horarios disponibles.");

        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "¿Tienen lugar mañana?");

        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(customersByPhone).doesNotContainKey(phone);
    }

    @Test
    void unknownNumberBookingIntentCollectsDataNormallyWithoutAskingNameUpfront() {
        String phone = "+595987111003";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(corte)));
        stubAi("Quiero reservar un turno", "INTENT: BOOK_APPOINTMENT\nCONFIDENCE: 0.6\nREPLY: no importa");

        ConversationResponse first = conversationService.processChannelConversation(
                1L, phone, "Quiero reservar un turno");

        // Sin servicio identificado, se muestra el catálogo — nunca se pide el nombre en este
        // punto, esté o no identificado el Customer.
        assertThat(first.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(first.getReply()).contains("Corte");
        assertThat(customersByPhone).doesNotContainKey(phone);
    }

    @Test
    void firstMessageGreetingPlusServiceQueryAnswersImmediatelyWithoutAskingName() {
        String phone = "+595987111004";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(corte)));
        stubAi("Hola, ¿qué servicios ofrecen?", "INTENT: LIST_SERVICES\nCONFIDENCE: 0.9\nREPLY: no importa");

        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Hola, ¿qué servicios ofrecen?");

        assertThat(result.getReply()).contains("Peluquería Elegance");
        assertThat(result.getReply()).contains("Corte");
        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(customersByPhone).doesNotContainKey(phone);
    }

    @Test
    void existingCustomerGreetingDoesNotAskForNameOrStartBookingAutomatically() {
        String phone = "+595981222444";
        existingCustomer(phone, "Cristian");
        stubAi("Hola", "INTENT: GREETING\nCONFIDENCE: 0.9\n"
                + "REPLY: ¿Te ayudo a reservar un turno o necesitas información?");

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Hola");

        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
    }

    // ---------------------------------------------------------------------------------------
    // AJUSTE 6: saludo inicial
    // ---------------------------------------------------------------------------------------

    @Test
    void initialGreetingUsesBusinessNameAndStillAddressesTheOriginalMessageInTheSameTurn() {
        String phone = "+595987000002";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(corte)));
        stubAi("Hola, quiero reservar mañana a las 10",
                "INTENT: BOOK_APPOINTMENT\nSTART_AT: mañana a las 10\nCONFIDENCE: 0.8\nREPLY: no importa");

        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Hola, quiero reservar mañana a las 10");

        // El saludo del negocio acompaña la primera respuesta, pero el turno avanza el flujo de
        // reserva (catálogo) en vez de detenerse a pedir el nombre: Customer no es prerequisito.
        assertThat(result.getReply()).contains("Peluquería Elegance");
        assertThat(result.getReply()).contains("Corte");
        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
    }

    @Test
    void greetingIsOnlySentOnceForTheSameConversation() {
        String phone = "+595987000003";
        existingCustomer(phone, "Ana");
        stubAi("Hola", "INTENT: GREETING\nCONFIDENCE: 0.9\nREPLY: Estoy para ayudarte.");
        stubAi("Otra vez hola", "INTENT: GREETING\nCONFIDENCE: 0.9\nREPLY: Decime en qué te ayudo.");

        ConversationResponse first = conversationService.processChannelConversation(1L, phone, "Hola");
        ConversationResponse second = conversationService.processChannelConversation(1L, phone, "Otra vez hola");

        assertThat(first.getReply()).contains("Peluquería Elegance");
        assertThat(second.getReply()).doesNotContain("Peluquería Elegance");
    }

    // ---------------------------------------------------------------------------------------
    // Confirmación obligatoria antes de crear (requisito crítico)
    // ---------------------------------------------------------------------------------------

    @Test
    void appointmentIsNotCreatedBeforeExplicitConfirmation() {
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking("+595981333444", corte, juan);

        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void positiveConfirmationCreatesTheAppointment() {
        String phone = "+595981333555";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);

        AppointmentResponse response = new AppointmentResponse();
        response.setId(200L);
        response.setServiceName("Corte");
        response.setEmployeeName("Juan Gómez");
        response.setStartAt(Instant.now().plus(1, ChronoUnit.DAYS));
        when(appointmentService.create(eq(1L), any())).thenReturn(response);

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Sí");

        assertThat(result.getAppointmentId()).isEqualTo(200L);
        assertThat(result.getIntent()).isEqualTo(ConversationIntent.CONFIRM_APPOINTMENT);
        verify(appointmentService).create(eq(1L), any());
    }

    @Test
    void negativeConfirmationDoesNotCreateTheAppointment() {
        String phone = "+595981333666";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "No");

        assertThat(result.getAppointmentId()).isNull();
        assertThat(result.getIntent()).isEqualTo(ConversationIntent.REJECT_APPOINTMENT);
        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void changingTheTimeDuringConfirmationDropsThePreviousProposalAndAsksToConfirmTheNewOne() {
        String phone = "+595981333777";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);
        stubAi("Mejor a las 17", "INTENT: BOOK_APPOINTMENT\nSTART_AT: a las 17\nCONFIDENCE: 0.6\nREPLY: no importa");

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Mejor a las 17");

        assertThat(result.getReply()).contains("17:00");
        assertThat(result.getReply()).contains("¿Confirmás?");
        assertThat(result.getAppointmentId()).isNull();
        verify(appointmentService, never()).create(any(), any());

        AppointmentResponse response = new AppointmentResponse();
        response.setId(300L);
        response.setServiceName("Corte");
        response.setEmployeeName("Juan Gómez");
        response.setStartAt(Instant.now().plus(1, ChronoUnit.DAYS));
        when(appointmentService.create(eq(1L), any())).thenReturn(response);

        ConversationResponse confirmed = conversationService.processChannelConversation(1L, phone, "Sí");

        assertThat(confirmed.getAppointmentId()).isEqualTo(300L);
        verify(appointmentService, org.mockito.Mockito.times(1)).create(eq(1L), any());
    }

    @Test
    void revalidatesOnConfirmationAndDoesNotCreateWhenTheSlotBecameUnavailable() {
        String phone = "+595981333888";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);
        when(appointmentService.create(eq(1L), any())).thenThrow(
                new BusinessException("La cita se superpone con otra cita existente del empleado"));

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Sí");

        assertThat(result.getAppointmentId()).isNull();
        assertThat(result.getReply().toLowerCase()).contains("disponible");
        verify(appointmentService).create(eq(1L), any());
    }

    @Test
    void customerDeletedWhileConfirmingKeepsTheDraftAndAsksForTheNameAgain() {
        String phone = "+595981333777";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);
        when(appointmentService.create(eq(1L), any())).thenThrow(
                new com.victor.appointmentmanager.api.modules.customers.exception.CustomerNotFoundException("borrado"));

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Sí");

        assertThat(result.getAppointmentId()).isNull();
        assertThat(result.getReply().toLowerCase()).contains("nombre");
        assertThat(result.getReply().toLowerCase()).doesNotContain("disponible");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_CUSTOMER_NAME);
        assertThat(state.getCustomerId()).isNull();
        assertThat(state.hasPendingService()).isTrue();
        assertThat(state.hasPendingEmployee()).isTrue();
        assertThat(state.getPendingStartAt()).isNotNull();
    }

    @Test
    void fallsBackToDefaultReplyWhenAiResponseIsBlank() {
        existingCustomer("595981000000", "Ana");
        stubAi("???", "");

        ConversationResponse result = conversationService.processChannelConversation(1L, "595981000000", "???");

        assertThat(result.getIntent()).isEqualTo(ConversationIntent.UNKNOWN);
        assertThat(result.getAppointmentId()).isNull();
        assertThat(result.getReply()).isNotBlank();
    }

    // ---------------------------------------------------------------------------------------
    // Corrección: estado conversacional acumulativo. Un dato ya recopilado (servicio, fecha,
    // profesional) no debe perderse porque un mensaje posterior solo aporte un dato nuevo.
    // ---------------------------------------------------------------------------------------

    // TEST 1 / TEST 5
    @Test
    void serviceAndDateSurviveAcrossTurnsWhenOnlyTimeIsAddedNext() {
        String phone = "+595981555001";
        existingCustomer(phone, "Cristian");
        Service corteBarba = service(6L, "Corte Barba", new BigDecimal("45000"));
        Employee juan = employee(3L, "Juan", "Gómez", corteBarba);
        stubServiceLookup("Corte Barba", corteBarba);
        stubEmployeeListing(juan);

        stubAi("Quiero un corte barba hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Barba\nSTART_AT: hoy\nCONFIDENCE: 0.8\n"
                        + "REPLY: no importa");
        ConversationResponse first = conversationService.processChannelConversation(
                1L, phone, "Quiero un corte barba hoy");
        assertThat(first.getReply()).contains("¿A qué hora te gustaría?");

        stubAi("Para las 9", "INTENT: BOOK_APPOINTMENT\nSTART_AT: a las 9\nCONFIDENCE: 0.7\nREPLY: no importa");
        ConversationResponse second = conversationService.processChannelConversation(1L, phone, "Para las 9");

        // No debe pedir de nuevo servicio ni fecha, ni "olvidarlos": el mensaje debe reflejar
        // ambos datos ya conocidos en la propuesta de confirmación.
        assertThat(second.getReply()).doesNotContain("¿Qué servicio");
        assertThat(second.getReply()).doesNotContain("¿Para cuándo");
        assertThat(second.getReply()).contains("Corte Barba");
        assertThat(second.getReply()).contains("Juan Gómez");
        assertThat(second.getReply()).contains("¿Confirmás?");
    }

    // TEST 2
    @Test
    void pronounReferenceResolvesToLastMentionedEmployeeWithoutAskingAgain() {
        String phone = "+595981555003";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(juan);
        stubFullDaySchedule(juan);

        stubAi("¿Juan está disponible hoy a las 10?",
                "INTENT: CHECK_AVAILABILITY\nEMPLOYEE_NAME: Juan\nSTART_AT: hoy a las 10\nCONFIDENCE: 0.8\n"
                        + "REPLY: no importa");
        ConversationResponse availability = conversationService.processChannelConversation(
                1L, phone, "¿Juan está disponible hoy a las 10?");
        assertThat(availability.getReply()).contains("disponible");

        stubAi("Quiero reservar con él",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nCONFIDENCE: 0.6\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero reservar con él");

        assertThat(result.getReply()).doesNotContain("¿Con qué profesional");
        assertThat(result.getReply()).contains("Juan Gómez");
    }

    // TEST 3 / TEST 8
    @Test
    void checkAvailabilityQuestionReusesExistingDraftAndExecutesImmediately() {
        String phone = "+595981555004";
        existingCustomer(phone, "Cristian");
        Employee juan = employee(3L, "Juan", "Gómez");
        stubEmployeeListing(juan);
        stubFullDaySchedule(juan);

        stubAi("¿Juan está disponible hoy a las 10?",
                "INTENT: CHECK_AVAILABILITY\nEMPLOYEE_NAME: Juan\nSTART_AT: hoy a las 10\nCONFIDENCE: 0.8\n"
                        + "REPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "¿Juan está disponible hoy a las 10?");

        stubAi("¿Está disponible?",
                "INTENT: CHECK_AVAILABILITY\nCONFIDENCE: 0.6\nREPLY: Déjame verificar la disponibilidad.");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "¿Está disponible?");

        // Debe ejecutar la consulta real con los datos ya conocidos (empleado/horario), no
        // repetir la promesa de la IA ni volver a pedir servicio/día/horario.
        assertThat(result.getReply()).doesNotContain("Déjame verificar");
        assertThat(result.getReply()).contains("disponible");
        assertThat(result.getReply()).doesNotContain("¿Qué servicio");
    }

    // TEST 8 (variante desde el flujo de reserva normal)
    @Test
    void sufficientDataInASingleMessageNeverLeavesAPlaceholderPromiseUnexecuted() {
        String phone = "+595981555005";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        existingCustomer(phone, "Cristian");
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(juan);

        stubAi("Déjame reservar con Juan hoy a las 9",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nEMPLOYEE_NAME: Juan\nSTART_AT: hoy a las 9\n"
                        + "CONFIDENCE: 0.8\nREPLY: Déjame verificar la disponibilidad para ese horario.");

        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Déjame reservar con Juan hoy a las 9");

        assertThat(result.getReply()).doesNotContain("Déjame verificar");
        assertThat(result.getReply()).contains("¿Confirmás?");
        assertThat(result.getAppointmentId()).isNull();
    }

    // TEST 4
    @Test
    void dateDoesNotMutateAcrossSeveralFollowUpMessages() {
        String phone = "+595981555002";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(juan);

        stubAi("Quiero un corte hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: hoy\nCONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte hoy");

        stubAi("¿Cuánto cuesta?", "INTENT: UNKNOWN\nCONFIDENCE: 0.3\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "¿Cuánto cuesta?");

        stubAi("Para las 9", "INTENT: BOOK_APPOINTMENT\nSTART_AT: a las 9\nCONFIDENCE: 0.7\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Para las 9");

        assertThat(result.getReply()).contains("hoy");
        assertThat(result.getReply()).doesNotContain("mañana");
    }

    // TEST 6 / TEST 7: durante la confirmación, cambiar un solo dato conserva el resto
    @Test
    void changingOnlyTheTimeDuringConfirmationKeepsServiceAndEmployee() {
        String phone = "+595981555008";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);

        stubAi("Mejor a las 10", "INTENT: BOOK_APPOINTMENT\nSTART_AT: a las 10\nCONFIDENCE: 0.6\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Mejor a las 10");

        assertThat(result.getReply()).contains("10:00");
        assertThat(result.getReply()).contains("Corte");
        assertThat(result.getReply()).contains("Juan Gómez");
        assertThat(result.getReply()).contains("¿Confirmás?");
    }

    @Test
    void changingOnlyTheDateDuringConfirmationKeepsServiceEmployeeAndTime() {
        String phone = "+595981555007";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);

        stubAi("Mejor el próximo lunes",
                "INTENT: BOOK_APPOINTMENT\nSTART_AT: el próximo lunes a las 14\nCONFIDENCE: 0.6\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Mejor el próximo lunes");

        assertThat(result.getReply()).contains("Corte");
        assertThat(result.getReply()).contains("Juan Gómez");
        assertThat(result.getReply()).contains("¿Confirmás?");
        assertThat(result.getAppointmentId()).isNull();
    }

    // TEST 9
    @Test
    void confirmationUsesExactlyTheServiceEmployeeAndStartAtFromTheProposal() {
        String phone = "+595981555006";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);

        ArgumentCaptor<CreateAppointmentRequest> captor = ArgumentCaptor.forClass(CreateAppointmentRequest.class);
        AppointmentResponse response = new AppointmentResponse();
        response.setId(500L);
        response.setServiceName("Corte");
        response.setEmployeeName("Juan Gómez");
        response.setStartAt(Instant.now().plus(1, ChronoUnit.DAYS));
        when(appointmentService.create(eq(1L), captor.capture())).thenReturn(response);

        conversationService.processChannelConversation(1L, phone, "Sí");

        CreateAppointmentRequest used = captor.getValue();
        assertThat(used.getServiceId()).isEqualTo(4L);
        assertThat(used.getEmployeeId()).isEqualTo(3L);
        assertThat(used.getStartAt()).isNotNull();
    }

    // TEST 10
    @Test
    void plainGreetingNeverAsksForServiceNameOrCreatesCustomer() {
        String phone = "+595981555009";
        stubAi("Hola", "INTENT: GREETING\nCONFIDENCE: 0.9\n"
                + "REPLY: ¿Te ayudo a reservar un turno o necesitas información sobre nuestros servicios?");

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Hola");

        assertThat(result.getReply()).doesNotContain("¿Qué servicio");
        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(customersByPhone).doesNotContainKey(phone);
    }

    // ---------------------------------------------------------------------------------------
    // Corrección: ciclo de vida de ConversationState. La memoria conversacional no debe
    // sobrevivir indefinidamente: un borrador abandonado (en cualquier etapa, no solo
    // AWAITING_CONFIRMATION) debe expirar por inactividad, y una reserva completada o cancelada
    // debe dejar la conversación limpia para el próximo mensaje.
    // ---------------------------------------------------------------------------------------

    // TEST 1
    @Test
    void activeDraftWithinTimeoutPreservesServiceAndDateWhenOnlyTimeArrives() {
        String phone = "+595981666001";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(juan);

        stubAi("Quiero un corte hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: hoy\nCONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte hoy");

        backdateState(1L, phone, Duration.ofMinutes(5));

        stubAi("Para las 10", "INTENT: BOOK_APPOINTMENT\nSTART_AT: a las 10\nCONFIDENCE: 0.7\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Para las 10");

        assertThat(result.getReply()).contains("Corte");
        assertThat(result.getReply()).contains("¿Confirmás?");
    }

    // TEST 2
    @Test
    void expiredDraftIsNotReusedWhenPlainGreetingArrivesLater() {
        String phone = "+595981666002";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        stubServiceLookup("Corte", corte);

        stubAi("Quiero un corte hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: hoy\nCONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte hoy");

        backdateState(1L, phone, Duration.ofMinutes(60));

        stubAi("Hola", "INTENT: GREETING\nCONFIDENCE: 0.9\n"
                + "REPLY: ¿Te ayudo a reservar un turno o necesitas información?");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Hola");

        assertThat(result.getReply()).doesNotContain("¿A qué hora");
        assertThat(result.getReply()).contains("Peluquería Elegance");
    }

    // TEST 3
    @Test
    void expiredStatePlusNewBookingMessageStartsFreshUsingOnlyNewData() {
        String phone = "+595981666003";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Service color = service(5L, "Coloración", new BigDecimal("150000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte, color);
        stubServiceLookup("Corte", corte);
        stubServiceLookup("Coloración", color);
        stubEmployeeListing(juan);

        stubAi("Quiero una coloración hoy", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Coloración\nSTART_AT: hoy\n"
                + "CONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero una coloración hoy");

        backdateState(1L, phone, Duration.ofMinutes(60));

        stubAi("Quiero reservar un corte mañana a las 11",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: mañana a las 11\nCONFIDENCE: 0.8\n"
                        + "REPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero reservar un corte mañana a las 11");

        assertThat(result.getReply()).contains("Corte");
        assertThat(result.getReply()).doesNotContain("Coloración");
        assertThat(result.getReply()).contains("¿Confirmás?");
    }

    // TEST 4
    @Test
    void completedAppointmentDoesNotLeakIntoTheNextGreeting() {
        String phone = "+595981666004";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);

        AppointmentResponse response = new AppointmentResponse();
        response.setId(700L);
        response.setServiceName("Corte");
        response.setEmployeeName("Juan Gómez");
        response.setStartAt(Instant.now().plus(1, ChronoUnit.DAYS));
        when(appointmentService.create(eq(1L), any())).thenReturn(response);
        conversationService.processChannelConversation(1L, phone, "Sí");

        stubAi("Hola", "INTENT: GREETING\nCONFIDENCE: 0.9\nREPLY: ¿En qué puedo ayudarte?");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Hola");

        assertThat(result.getReply()).doesNotContain("¿Confirmás?");
        assertThat(result.getReply()).doesNotContain("Corte");
        assertThat(result.getReply()).doesNotContain("¿A qué hora");
    }

    // TEST 5
    @Test
    void explicitCancellationDuringCollectionClearsDraftAndNextGreetingIsClean() {
        String phone = "+595981666005";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        stubServiceLookup("Corte", corte);

        stubAi("Quiero un corte hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: hoy\nCONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte hoy");

        ConversationResponse cancelled = conversationService.processChannelConversation(1L, phone, "Cancelar");
        assertThat(cancelled.getReply()).contains("cancelé");
        assertThat(cancelled.getIntent()).isEqualTo(ConversationIntent.REJECT_APPOINTMENT);

        stubAi("Hola", "INTENT: GREETING\nCONFIDENCE: 0.9\nREPLY: ¿En qué puedo ayudarte?");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Hola");

        assertThat(result.getReply()).doesNotContain("¿A qué hora");
    }

    // TEST 6
    @Test
    void expiredStateStillReusesExistingCustomerWithoutAskingPhoneOrDuplicating() {
        String phone = "+595981666006";
        Customer cristian = existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        stubServiceLookup("Corte", corte);

        stubAi("Quiero un corte hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: hoy\nCONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte hoy");

        backdateState(1L, phone, Duration.ofMinutes(60));

        stubAi("Quiero reservar", "INTENT: BOOK_APPOINTMENT\nCONFIDENCE: 0.6\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Quiero reservar");

        assertThat(result.getReply().toLowerCase()).doesNotContain("teléfono").doesNotContain("telefono");
        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(customersByPhone).hasSize(1);
        assertThat(customersByPhone.get(phone).getId()).isEqualTo(cristian.getId());
    }

    // TEST 7
    @Test
    void validPendingConfirmationStillCreatesAppointmentWhenConfirmedInTime() {
        String phone = "+595981666007";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);

        backdateState(1L, phone, Duration.ofMinutes(10));

        AppointmentResponse response = new AppointmentResponse();
        response.setId(800L);
        response.setServiceName("Corte");
        response.setEmployeeName("Juan Gómez");
        response.setStartAt(Instant.now().plus(1, ChronoUnit.DAYS));
        when(appointmentService.create(eq(1L), any())).thenReturn(response);

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Sí");

        assertThat(result.getAppointmentId()).isEqualTo(800L);
        verify(appointmentService).create(eq(1L), any());
    }

    // TEST 8
    @Test
    void expiredPendingConfirmationDoesNotCreateAppointmentEvenWithPositiveReply() {
        String phone = "+595981666008";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);

        backdateState(1L, phone, Duration.ofMinutes(60));

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Sí");

        assertThat(result.getAppointmentId()).isNull();
        assertThat(result.getReply()).contains("venció");
        verify(appointmentService, never()).create(any(), any());
    }

    // TEST 9
    @Test
    void greetingCombinedWithNewDataWithinTimeoutStillExtractsTheData() {
        String phone = "+595981666009";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(juan);

        stubAi("Quiero un corte hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: hoy\nCONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte hoy");

        stubAi("Hola, perdón, a las 10",
                "INTENT: BOOK_APPOINTMENT\nSTART_AT: a las 10\nCONFIDENCE: 0.7\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Hola, perdón, a las 10");

        assertThat(result.getReply()).contains("10:00");
        assertThat(result.getReply()).contains("¿Confirmás?");
    }

    // TEST 10
    @Test
    void pureGreetingInACleanConversationOnlyOffersHelp() {
        String phone = "+595981666010";
        stubAi("Hola", "INTENT: GREETING\nCONFIDENCE: 0.9\n"
                + "REPLY: ¿Te ayudo a reservar un turno o necesitas información sobre nuestros servicios?");

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Hola");

        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(result.getReply()).doesNotContain("¿Qué servicio");
        assertThat(result.getReply()).doesNotContain("¿A qué hora");
        assertThat(result.getReply()).doesNotContain("¿Para cuándo");
        // El saludo puro se redacta determinísticamente en backend (menú principal), no con el texto libre de la IA.
        assertThat(result.getReply()).contains("¿En qué puedo ayudarte?").contains("1. 📅 Reservar un turno");
    }

    // ---------------------------------------------------------------------------------------
    // Corrección: flujo corto y determinista. El backend debe resolver con datos reales
    // (Employee-Service, Schedule, overlap) en lugar de convertir la reserva en un formulario
    // campo por campo, y una selección de profesional ya hecha nunca debe pisarse en silencio.
    // ---------------------------------------------------------------------------------------

    // TEST 1 / TEST 2
    @Test
    void bookingIntentWithoutServiceShowsFullCatalogWithPricesImmediately() {
        String phone = "+595981777001";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(premium, barba)));

        stubAi("Quiero reservar un turno", "INTENT: BOOK_APPOINTMENT\nCONFIDENCE: 0.6\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero reservar un turno");

        assertThat(result.getReply()).contains("2. Corte Premium — Gs. 65.000");
        assertThat(result.getReply()).contains("1. Corte Barba — Gs. 45.000");
        assertThat(result.getReply()).contains("¿Cuál te gustaría reservar?");
        assertThat(result.getReply()).doesNotContain("profesional");
    }

    // ---------------------------------------------------------------------------------------
    // Bug reportado en QA (segunda vuelta): la respuesta corta "Corte premium"/"Corte barba"
    // seguía re-listando los servicios pese al ajuste anterior, porque la IA la clasificaba como
    // LIST_SERVICES — una rama de respondCollecting que corta el flujo ANTES de llegar a
    // mergeParsedIntoDraft (donde vivía el fix anterior). La resolución determinista ahora corre
    // ANTES de invocar a la IA: si el mensaje coincide exacto/normalizado con un único Service
    // activo, se resuelve sin siquiera preguntarle al modelo, así el resultado no depende de qué
    // intent le asigne a un mensaje ambiguo. No se stubea la IA para el mensaje corto en estos
    // tests a propósito: si el código intentara clasificarlo, el mock lanzaría un mismatch.
    // ---------------------------------------------------------------------------------------

    @Test
    void shortServiceSelectionReplyResolvesServiceWithoutRelistingCatalogAndContinuesToDateTime() {
        String phone = "+595981999001";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        Employee juan = employee(3L, "Juan", "Gómez", premium);
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(premium, barba)));
        stubServiceLookup("Corte Premium", premium);
        stubEmployeeListing(juan);

        stubAi("Me gustaría reservar un turno", "INTENT: BOOK_APPOINTMENT\nCONFIDENCE: 0.6\nREPLY: no importa");
        ConversationResponse first = conversationService.processChannelConversation(
                1L, phone, "Me gustaría reservar un turno");
        assertThat(first.getReply()).contains("2. Corte Premium — Gs. 65.000");
        assertThat(first.getReply()).contains("1. Corte Barba — Gs. 45.000");

        ConversationResponse second = conversationService.processChannelConversation(1L, phone, "Corte premium");

        assertThat(second.getReply()).doesNotContain("Corte Premium — Gs.");
        assertThat(second.getReply()).doesNotContain("Corte Barba — Gs.");
        assertThat(second.getReply()).doesNotContain("¿Cuál te gustaría reservar?");
        assertThat(second.getReply()).contains("¿Para cuándo te gustaría el turno?");
        verify(aiProvider, never()).generateResponse(anyString(), eq("Corte premium"));

        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingServiceId()).isEqualTo(4L);

        stubAi("Mañana a las 10", "INTENT: BOOK_APPOINTMENT\nSTART_AT: mañana a las 10\nCONFIDENCE: 0.7\n"
                + "REPLY: no importa");
        ConversationResponse third = conversationService.processChannelConversation(1L, phone, "Mañana a las 10");
        assertThat(third.getReply()).contains("¿Confirmás?");
        assertThat(third.getAppointmentId()).isNull();

        AppointmentResponse response = new AppointmentResponse();
        response.setId(600L);
        response.setServiceName("Corte Premium");
        response.setEmployeeName("Juan Gómez");
        response.setStartAt(Instant.now().plus(1, ChronoUnit.DAYS));
        when(appointmentService.create(eq(1L), any())).thenReturn(response);

        ConversationResponse fourth = conversationService.processChannelConversation(1L, phone, "Sí");
        assertThat(fourth.getAppointmentId()).isEqualTo(600L);
    }

    @Test
    void secondShortServiceSelectionReplySelectsCorteBarbaWithoutRelistingCatalog() {
        String phone = "+595981999002";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(premium, barba)));

        stubAi("Me gustaría reservar un turno", "INTENT: BOOK_APPOINTMENT\nCONFIDENCE: 0.6\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Me gustaría reservar un turno");

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Corte barba");

        assertThat(result.getReply()).doesNotContain("¿Cuál te gustaría reservar?");
        assertThat(result.getReply()).doesNotContain("Corte Premium — Gs.");
        verify(aiProvider, never()).generateResponse(anyString(), eq("Corte barba"));

        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingServiceId()).isEqualTo(6L);
    }

    @Test
    void fullSentenceServiceSelectionStillGoesThroughAiExtraction() {
        String phone = "+595981999003";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(premium)));
        stubServiceLookup("Corte Premium", premium);

        stubAi("Me gustaría reservar corte premium",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Premium\nCONFIDENCE: 0.85\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Me gustaría reservar corte premium");

        assertThat(result.getReply()).contains("¿Para cuándo te gustaría el turno?");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingServiceId()).isEqualTo(4L);
    }

    @Test
    void shortServiceSelectionReplyIsCaseInsensitive() {
        String phone = "+595981999004";
        existingCustomer(phone, "Cristian");
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(barba)));

        stubAi("Quiero reservar un turno", "INTENT: BOOK_APPOINTMENT\nCONFIDENCE: 0.6\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero reservar un turno");

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "CORTE BARBA");

        assertThat(result.getReply()).doesNotContain("¿Cuál te gustaría reservar?");
        verify(aiProvider, never()).generateResponse(anyString(), eq("CORTE BARBA"));
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingServiceId()).isEqualTo(6L);
    }

    @Test
    void newCustomerShortServiceSelectionIsNeverMisreadAsCustomerName() {
        String phone = "+595981999005";
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(barba)));

        stubAi("Quiero reservar un turno", "INTENT: BOOK_APPOINTMENT\nCONFIDENCE: 0.6\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero reservar un turno");

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Corte barba");

        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(customersByPhone).doesNotContainKey(phone);
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingServiceId()).isEqualTo(6L);
    }

    // TEST 3
    @Test
    void selectingServiceDoesNotAskForEmployeeBeforeDateAndTime() {
        String phone = "+595981777003";
        existingCustomer(phone, "Cristian");
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        Employee juan = employee(3L, "Juan", "Gómez", barba);
        Employee victor = employee(7L, "Victor", "Chamorro", barba);
        stubServiceLookup("Corte Barba", barba);
        stubEmployeeListing(juan, victor);

        stubAi("Corte Barba", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Barba\nCONFIDENCE: 0.8\n"
                + "REPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Corte Barba");

        assertThat(result.getReply()).doesNotContain("profesional");
        assertThat(result.getReply()).contains("¿Para cuándo");
    }

    // TEST 4
    @Test
    void oneAvailableEmployeeIsAutoAssignedWhenServiceDateAndTimeAreKnown() {
        String phone = "+595981777004";
        existingCustomer(phone, "Cristian");
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        Employee juan = employee(3L, "Juan", "Gómez", barba);
        stubServiceLookup("Corte Barba", barba);
        stubEmployeeListing(juan);

        stubAi("Corte Barba hoy a las 09:00",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Barba\nSTART_AT: hoy a las 09:00\nCONFIDENCE: 0.8\n"
                        + "REPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Corte Barba hoy a las 09:00");

        assertThat(result.getReply()).contains("Juan Gómez");
        assertThat(result.getReply()).contains("Gs. 45.000");
        assertThat(result.getReply()).contains("¿Confirmás?");
    }

    // TEST 5
    @Test
    void multipleAvailableEmployeesAsksWhichOneToUse() {
        String phone = "+595981777005";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", premium);
        Employee victor = employee(7L, "Victor", "Chamorro", premium);
        stubServiceLookup("Corte Premium", premium);
        stubEmployeeListing(juan, victor);

        stubAi("Corte Premium mañana a las 15:00",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Premium\nSTART_AT: mañana a las 15:00\n"
                        + "CONFIDENCE: 0.8\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Corte Premium mañana a las 15:00");

        assertThat(result.getReply()).contains("Juan Gómez");
        assertThat(result.getReply()).contains("Victor Chamorro");
        assertThat(result.getReply()).contains("¿Con cuál prefieres reservar?");
    }

    // TEST 6 / TEST 7: el bug real de QA — Juan nunca debe terminar reemplazado por Victor
    @Test
    void explicitlySelectedEmployeeSurvivesLaterServiceRestatementAndIsNeverAutoReplaced() {
        String phone = "+595981777006";
        existingCustomer(phone, "Cristian");
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        Employee juan = employee(3L, "Juan", "Gómez", barba);
        Employee victor = employee(7L, "Victor", "Chamorro", barba);
        stubServiceLookup("Corte Barba", barba);
        stubEmployeeListing(juan, victor);

        stubAi("Quiero con Juan", "INTENT: BOOK_APPOINTMENT\nEMPLOYEE_NAME: Juan\nCONFIDENCE: 0.7\n"
                + "REPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero con Juan");

        // El servicio se afirma DESPUÉS del profesional: no debe pisar a Juan.
        stubAi("Corte Barba", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Barba\nCONFIDENCE: 0.7\n"
                + "REPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Corte Barba");

        stubAi("Hoy a las 09:00", "INTENT: BOOK_APPOINTMENT\nSTART_AT: hoy a las 09:00\nCONFIDENCE: 0.7\n"
                + "REPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Hoy a las 09:00");

        assertThat(result.getReply()).contains("Juan Gómez");
        assertThat(result.getReply()).doesNotContain("Victor");
        assertThat(result.getReply()).contains("¿Confirmás?");
    }

    // TEST 10
    @Test
    void providingOnlyTheMissingTimeTriggersAvailabilityCheckInTheSameTurn() {
        String phone = "+595981777010";
        existingCustomer(phone, "Cristian");
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        Employee juan = employee(3L, "Juan", "Gómez", barba);
        stubServiceLookup("Corte Barba", barba);
        stubEmployeeListing(juan);

        stubAi("Corte Barba con Juan hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Barba\nEMPLOYEE_NAME: Juan\nSTART_AT: hoy\n"
                        + "CONFIDENCE: 0.8\nREPLY: no importa");
        ConversationResponse first = conversationService.processChannelConversation(
                1L, phone, "Corte Barba con Juan hoy");
        assertThat(first.getReply()).contains("¿A qué hora");

        stubAi("Para las 14 horas", "INTENT: BOOK_APPOINTMENT\nSTART_AT: a las 14\nCONFIDENCE: 0.6\n"
                + "REPLY: Déjame verificar la disponibilidad.");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Para las 14 horas");

        assertThat(result.getReply()).doesNotContain("Déjame verificar");
        assertThat(result.getReply()).contains("14:00");
        assertThat(result.getReply()).contains("¿Confirmás?");
    }

    // TEST 17: disponibilidad debe considerar la relación Employee-Service
    @Test
    void availabilityExcludesEmployeesNotAssignedToTheRequestedService() {
        String phone = "+595981777017";
        existingCustomer(phone, "Cristian");
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", barba);
        Employee victor = employee(7L, "Victor", "Chamorro", premium);
        stubServiceLookup("Corte Barba", barba);
        stubEmployeeListing(juan, victor);

        stubAi("Corte Barba hoy a las 09:00",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Barba\nSTART_AT: hoy a las 09:00\nCONFIDENCE: 0.8\n"
                        + "REPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Corte Barba hoy a las 09:00");

        assertThat(result.getReply()).contains("Juan Gómez");
        assertThat(result.getReply()).doesNotContain("Victor");
    }

    // TEST 18: disponibilidad debe considerar el Schedule real del empleado. La regla de horario
    // laboral vive en AppointmentServiceImpl (única fuente de verdad, expuesta vía
    // AppointmentService#isAvailable); este test simula ese resultado a través del mismo método
    // que ConversationServiceImpl consulta, sin duplicar la lógica de Schedule aquí.
    @Test
    void availabilityExcludesEmployeesOutsideTheirWorkingHours() {
        String phone = "+595981777018";
        existingCustomer(phone, "Cristian");
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        Employee juan = employee(3L, "Juan", "Gómez", barba);
        stubServiceLookup("Corte Barba", barba);
        stubEmployeeListing(juan);
        when(appointmentService.isAvailable(eq(1L), eq(3L), nullable(Long.class), any(Instant.class)))
                .thenReturn(false);

        stubAi("Corte Barba hoy a las 15:00",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Barba\nSTART_AT: hoy a las 15:00\nCONFIDENCE: 0.8\n"
                        + "REPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Corte Barba hoy a las 15:00");

        assertThat(result.getReply()).contains("No hay disponibilidad");
    }

    // TEST 19: disponibilidad debe considerar superposición con otras citas. Misma nota que el
    // test anterior: la regla de overlap vive en AppointmentServiceImpl, no aquí.
    @Test
    void availabilityExcludesEmployeesWithOverlappingAppointment() {
        String phone = "+595981777019";
        existingCustomer(phone, "Cristian");
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        Employee juan = employee(3L, "Juan", "Gómez", barba);
        stubServiceLookup("Corte Barba", barba);
        stubEmployeeListing(juan);
        when(appointmentService.isAvailable(eq(1L), eq(3L), nullable(Long.class), any(Instant.class)))
                .thenReturn(false);

        stubAi("Corte Barba hoy a las 09:00",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Barba\nSTART_AT: hoy a las 09:00\nCONFIDENCE: 0.8\n"
                        + "REPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Corte Barba hoy a las 09:00");

        assertThat(result.getReply()).contains("No hay disponibilidad");
    }

    // ---------------------------------------------------------------------------------------
    // Comandos internos de QA: /reset y /terminate limpian el ConversationState manualmente,
    // sin pasar nunca por OpenAI, sin borrar Customer/Appointments.
    // ---------------------------------------------------------------------------------------

    // TEST 1 / TEST 7
    @Test
    void resetCommandClearsActiveDraftAndNeverInvokesOpenAi() {
        String phone = "+595981888001";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        stubServiceLookup("Corte", corte);
        stubAi("Quiero un corte hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: hoy\nCONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte hoy");

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "/reset");

        assertThat(result.getReply()).isEqualTo("Conversación reiniciada.");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.hasPendingService()).isFalse();
        assertThat(state.getPendingDate()).isNull();
        assertThat(state.getPendingStartAt()).isNull();
        assertThat(state.isGreeted()).isFalse();
        verify(aiProvider, never()).generateResponse(anyString(), eq("/reset"));
    }

    // TEST 2 / TEST 3
    @Test
    void terminateCommandBehavesExactlyLikeReset() {
        String phone = "+595981888002";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        stubServiceLookup("Corte", corte);
        stubAi("Quiero un corte hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: hoy\nCONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte hoy");

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "  /Terminate  ");

        assertThat(result.getReply()).isEqualTo("Conversación reiniciada.");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.hasPendingService()).isFalse();
        assertThat(state.getPendingDate()).isNull();
        verify(aiProvider, never()).generateResponse(anyString(), eq("/Terminate"));
    }

    // TEST 4
    @Test
    void resetCommandDoesNotAffectPersistedCustomer() {
        String phone = "+595981888004";
        Customer cristian = existingCustomer(phone, "Cristian");

        conversationService.processChannelConversation(1L, phone, "/reset");

        assertThat(customersByPhone).containsKey(phone);
        assertThat(customersByPhone.get(phone).getId()).isEqualTo(cristian.getId());
    }

    // TEST 6
    @Test
    void repeatingResetCommandIsSafeAndIdempotent() {
        String phone = "+595981888006";

        ConversationResponse first = conversationService.processChannelConversation(1L, phone, "/reset");
        ConversationResponse second = conversationService.processChannelConversation(1L, phone, "/reset");

        assertThat(first.getReply()).isEqualTo("Conversación reiniciada.");
        assertThat(second.getReply()).isEqualTo("Conversación reiniciada.");
    }

    // TEST 8
    @Test
    void greetingAfterResetStartsACleanConversation() {
        String phone = "+595981888008";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        stubServiceLookup("Corte", corte);
        stubAi("Quiero un corte hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: hoy\nCONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte hoy");

        conversationService.processChannelConversation(1L, phone, "/reset");

        stubAi("Hola", "INTENT: GREETING\nCONFIDENCE: 0.9\nREPLY: ¿En qué puedo ayudarte hoy?");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Hola");

        assertThat(result.getReply()).contains("Peluquería Elegance");
        assertThat(result.getReply()).doesNotContain("¿A qué hora");
    }

    // TEST 9
    @Test
    void bookingIntentAfterResetStartsFromScratch() {
        String phone = "+595981888009";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Service color = service(5L, "Coloración", new BigDecimal("150000"));
        stubServiceLookup("Corte", corte);
        stubServiceLookup("Coloración", color);
        stubAi("Quiero un corte hoy",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: hoy\nCONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte hoy");

        conversationService.processChannelConversation(1L, phone, "/reset");

        stubAi("Quiero reservar una coloración",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Coloración\nCONFIDENCE: 0.7\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero reservar una coloración");

        assertThat(result.getReply()).contains("¿Para cuándo");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingServiceId()).isIn(4L, 5L); // el orden del catálogo es detalle del formatter
        assertThat(state.getPendingDate()).isNull();
    }

    // TEST 10
    @Test
    void resetCommandWorksEvenDuringPendingConfirmation() {
        String phone = "+595981888010";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "/reset");

        assertThat(result.getReply()).isEqualTo("Conversación reiniciada.");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getStage()).isEqualTo(ConversationStage.COLLECTING);
        assertThat(state.getPendingStartAt()).isNull();

        // Un "Sí" tardío después del reset no debe crear ninguna cita.
        ConversationResponse afterReset = conversationService.processChannelConversation(1L, phone, "Sí");
        assertThat(afterReset.getAppointmentId()).isNull();
        verify(appointmentService, never()).create(any(), any());
    }

    // ---------------------------------------------------------------------------------------
    // AWAITING_CUSTOMER_NAME: Customer nunca es prerequisito para conversar ni armar el
    // borrador; solo entra en juego al confirmar. Un mensaje solo se interpreta como nombre
    // cuando el estado está exactamente en esta etapa, nunca por el solo hecho de que el
    // Customer sea desconocido.
    // ---------------------------------------------------------------------------------------

    @Test
    void serviceCorrectionMessageIsNeverMisreadAsCustomerNameForUnknownPhone() {
        String phone = "+595987000098";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        stubServiceLookup("Corte", corte);
        stubAi("Hola quiero reservar un corte",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nCONFIDENCE: 0.8\nREPLY: no importa");

        ConversationResponse first = conversationService.processChannelConversation(
                1L, phone, "Hola quiero reservar un corte");
        assertThat(first.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(customersByPhone).doesNotContainKey(phone);

        // Antes de esta simplificación, este mensaje se interpretaba como el nombre del cliente
        // (firstName="corte", lastName="+ barba") porque un booleano oculto (awaitingName) se
        // activaba apenas se detectaba una intención de reserva en un teléfono desconocido. Ahora
        // un mensaje solo se interpreta como nombre en ConversationStage.AWAITING_CUSTOMER_NAME.
        stubAi("corte + barba", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nCONFIDENCE: 0.6\nREPLY: no importa");
        ConversationResponse second = conversationService.processChannelConversation(1L, phone, "corte + barba");

        assertThat(customersByPhone).doesNotContainKey(phone);
        assertThat(second.getReply()).doesNotContain("¿Cuál es tu nombre?");
    }

    @Test
    void expiredAwaitingCustomerNameStageDoesNotCreateCustomerOrAppointmentFromStaleReply() {
        String phone = "+595987000099";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(juan);
        stubAi("Quiero un corte mañana a las 14",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: mañana a las 14\n"
                        + "CONFIDENCE: 0.9\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte mañana a las 14");

        ConversationResponse afterYes = conversationService.processChannelConversation(1L, phone, "Sí");
        assertThat(afterYes.getReply()).contains("¿Cuál es tu nombre?");

        backdateState(1L, phone, Duration.ofMinutes(60));

        stubAi("María López", "INTENT: UNKNOWN\nCONFIDENCE: 0.3\nREPLY: No logré entenderte, ¿podés repetirlo?");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "María López");

        assertThat(customersByPhone).doesNotContainKey(phone);
        assertThat(result.getAppointmentId()).isNull();
        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void confirmationIsNeverAskedTwiceForANewCustomer() {
        String phone = "+595987000096";
        Service corte = service(4L, "Corte", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(juan);
        stubAi("Quiero un corte mañana a las 14",
                "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: mañana a las 14\n"
                        + "CONFIDENCE: 0.9\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Quiero un corte mañana a las 14");
        conversationService.processChannelConversation(1L, phone, "Sí");

        AppointmentResponse response = new AppointmentResponse();
        response.setId(950L);
        response.setServiceName("Corte");
        response.setEmployeeName("Juan Gómez");
        response.setCustomerName("María López");
        response.setStartAt(Instant.now().plus(1, ChronoUnit.DAYS));
        when(appointmentService.create(eq(1L), any())).thenReturn(response);

        ConversationResponse afterName = conversationService.processChannelConversation(1L, phone, "María López");

        assertThat(afterName.getReply()).doesNotContain("¿Confirmás?");
        assertThat(afterName.getAppointmentId()).isEqualTo(950L);
        verify(appointmentService, org.mockito.Mockito.times(1)).create(eq(1L), any());
    }

    @Test
    void rescheduleIntentForUnknownCustomerRepliesWithNoAppointmentFoundInsteadOfAskingIdentity() {
        String phone = "+595987000097";
        stubAi("Quiero cambiar mi turno a mañana",
                "INTENT: RESCHEDULE_APPOINTMENT\nSTART_AT: mañana a las 10\nCONFIDENCE: 0.7\nREPLY: no importa");

        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero cambiar mi turno a mañana");

        assertThat(result.getReply()).contains("No encontré ninguna reserva");
        assertThat(result.getReply()).doesNotContain("¿Cuál es tu nombre?");
        assertThat(customersByPhone).doesNotContainKey(phone);
        verify(appointmentService, never()).reschedule(anyLong(), anyLong(), any());
    }

    // ---------------------------------------------------------------------------------------
    // AJUSTE 1-15: disponibilidad real en lista + interpretación correcta de día/hora/profesional
    // ---------------------------------------------------------------------------------------

    private static final ZoneId ASUNCION = ZoneId.of("America/Asuncion");

    private void selectCortePremiumOnly(String phone) {
        stubAi("Corte Premium", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Premium\nCONFIDENCE: 0.9\n"
                + "REPLY: no importa");
        ConversationResponse afterService = conversationService.processChannelConversation(1L, phone, "Corte Premium");
        assertThat(afterService.getReply()).contains("¿Para cuándo te gustaría el turno?");
    }

    // TEST 1/2/4: servicio ya conocido + "¿qué horarios tienen disponibles?" no vuelve a listar
    // servicios, responde en formato lista, y la lista viene de horarios reales (findAvailableSlots),
    // nunca de un volcado del Schedule bruto.
    @Test
    void checkAvailabilityListWithKnownServiceDoesNotRelistServicesAndUsesRealSlots() {
        String phone = "+595981900001";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte Premium", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte Premium", corte);
        stubEmployeeListing(juan);
        selectCortePremiumOnly(phone);

        LocalDate today = LocalDate.now(ASUNCION);
        Instant slot1 = ZonedDateTime.of(today, LocalTime.of(10, 0), ASUNCION).toInstant();
        Instant slot2 = ZonedDateTime.of(today, LocalTime.of(11, 0), ASUNCION).toInstant();
        when(appointmentService.findAvailableSlots(eq(1L), eq(3L), eq(4L), eq(today), anyInt()))
                .thenReturn(List.of(slot1, slot2));

        stubAi("¿Para cuándo tienen disponible y qué horarios?",
                "INTENT: CHECK_AVAILABILITY\nCONFIDENCE: 0.8\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "¿Para cuándo tienen disponible y qué horarios?");

        assertThat(result.getReply()).doesNotContain("¿Cuál te gustaría reservar?");
        assertThat(result.getReply()).doesNotContain("Corte Premium — Gs.");
        assertThat(result.getReply()).contains("•");
        assertThat(result.getReply()).contains("10:00");
        assertThat(result.getReply()).contains("11:00");
        assertThat(result.getReply()).contains("Corte Premium");
    }

    // TEST 8 (AJUSTE 8): varios profesionales realizan el servicio -> se listan agrupados por
    // profesional, cada uno con sus propios horarios reales.
    @Test
    void checkAvailabilityListGroupsByEmployeeWhenMultipleQualify() {
        String phone = "+595981900002";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte Premium", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        Employee victor = employee(7L, "Victor", "Chamorro", corte);
        stubServiceLookup("Corte Premium", corte);
        stubEmployeeListing(juan, victor);
        selectCortePremiumOnly(phone);

        LocalDate today = LocalDate.now(ASUNCION);
        when(appointmentService.findAvailableSlots(eq(1L), eq(3L), eq(4L), eq(today), anyInt()))
                .thenReturn(List.of(ZonedDateTime.of(today, LocalTime.of(10, 0), ASUNCION).toInstant()));
        when(appointmentService.findAvailableSlots(eq(1L), eq(7L), eq(4L), eq(today), anyInt()))
                .thenReturn(List.of(ZonedDateTime.of(today, LocalTime.of(9, 0), ASUNCION).toInstant()));

        stubAi("¿Qué horarios tienen?", "INTENT: CHECK_AVAILABILITY\nCONFIDENCE: 0.8\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "¿Qué horarios tienen?");

        assertThat(result.getReply()).contains("Juan Gómez");
        assertThat(result.getReply()).contains("Victor Chamorro");
        assertThat(result.getReply()).contains("10:00");
        assertThat(result.getReply()).contains("09:00");
    }

    // TEST 13: dentro de COLLECTING, tras pedir fecha/hora, una pregunta genérica de disponibilidad
    // se interpreta contra el borrador actual (servicio ya elegido), no como una intención nueva
    // desconectada ni como un volcado de texto libre de la IA.
    @Test
    void genericOptionsQuestionWhileCollectingUsesKnownDraftInsteadOfFreeText() {
        String phone = "+595981900003";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte Premium", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte Premium", corte);
        stubEmployeeListing(juan);
        selectCortePremiumOnly(phone);

        LocalDate today = LocalDate.now(ASUNCION);
        when(appointmentService.findAvailableSlots(eq(1L), eq(3L), eq(4L), eq(today), anyInt()))
                .thenReturn(List.of(ZonedDateTime.of(today, LocalTime.of(10, 0), ASUNCION).toInstant()));

        stubAi("¿Qué opciones tienen?", "INTENT: CHECK_AVAILABILITY\nCONFIDENCE: 0.7\n"
                + "REPLY: Déjame revisar la disponibilidad.");
        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "¿Qué opciones tienen?");

        assertThat(result.getReply()).doesNotContain("Déjame revisar");
        assertThat(result.getReply()).doesNotContain("¿Para cuándo te gustaría el turno?");
        assertThat(result.getReply()).contains("10:00");
    }

    // TEST 7 (AJUSTE 5/7): el nombre completo del profesional ("Juan Gómez") se resuelve
    // correctamente contra el Employee real (antes solo se buscaba por firstName y colapsaba en el
    // mensaje genérico), y el servicio ya elegido en el draft se conserva.
    @Test
    void fullNameEmployeeResolvesCorrectlyAndKeepsPreviouslyChosenService() {
        String phone = "+595981900004";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte Premium", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte Premium", corte);
        stubEmployeeListing(juan);
        selectCortePremiumOnly(phone);

        stubAi("Quiero para el jueves con Juan Gómez a las 10:00",
                "INTENT: BOOK_APPOINTMENT\nEMPLOYEE_NAME: Juan Gómez\nSTART_AT: el próximo jueves a las 10:00\n"
                        + "CONFIDENCE: 0.85\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero para el jueves con Juan Gómez a las 10:00");

        assertThat(result.getReply()).doesNotContain("No encontré a ese profesional");
        assertThat(result.getReply()).doesNotContain("no tenemos un profesional");
        assertThat(result.getReply()).contains("Juan Gómez");
        assertThat(result.getReply()).contains("Corte Premium");
    }

    // TEST 9: si el profesional explícito está realmente disponible, se pasa a confirmación
    // (Resultado A), sin quedarse en una pregunta ni en un mensaje de error.
    @Test
    void explicitEmployeeAvailableAtRequestedTimeReachesConfirmation() {
        String phone = "+595981900005";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte Premium", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte Premium", corte);
        stubEmployeeListing(juan);
        selectCortePremiumOnly(phone);

        stubAi("Quiero para el jueves con Juan Gómez a las 10:00",
                "INTENT: BOOK_APPOINTMENT\nEMPLOYEE_NAME: Juan Gómez\nSTART_AT: el próximo jueves a las 10:00\n"
                        + "CONFIDENCE: 0.85\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero para el jueves con Juan Gómez a las 10:00");

        assertThat(result.getReply()).contains("¿Confirmás?");
    }

    // TEST 8: un profesional explícito nunca se reemplaza en silencio por otro, aunque haya más de
    // uno habilitado para el servicio.
    @Test
    void explicitEmployeeAmongSeveralNeverAutoSwapsToAnother() {
        String phone = "+595981900006";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte Premium", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        Employee victor = employee(7L, "Victor", "Chamorro", corte);
        stubServiceLookup("Corte Premium", corte);
        stubEmployeeListing(juan, victor);
        selectCortePremiumOnly(phone);

        stubAi("Quiero para el jueves con Juan Gómez a las 10:00",
                "INTENT: BOOK_APPOINTMENT\nEMPLOYEE_NAME: Juan Gómez\nSTART_AT: el próximo jueves a las 10:00\n"
                        + "CONFIDENCE: 0.85\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero para el jueves con Juan Gómez a las 10:00");

        assertThat(result.getReply()).contains("Juan Gómez");
        assertThat(result.getReply()).doesNotContain("Victor");
    }

    // TEST 10 (Resultado B): el profesional explícito existe y realiza el servicio, pero está
    // ocupado a esa hora -> mensaje específico de horario ocupado, nunca el genérico "no tenemos
    // un profesional disponible para ese servicio".
    @Test
    void explicitEmployeeOccupiedGetsSpecificOccupiedMessage() {
        String phone = "+595981900007";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte Premium", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte Premium", corte);
        stubEmployeeListing(juan);
        selectCortePremiumOnly(phone);

        when(appointmentService.isAvailable(eq(1L), eq(3L), eq(4L), any(Instant.class))).thenReturn(false);
        when(appointmentService.checkAvailability(eq(1L), eq(3L), eq(4L), any(Instant.class)))
                .thenReturn(AvailabilityCheck.unavailable(AvailabilityReason.OVERLAPPING));

        stubAi("Quiero para el jueves con Juan Gómez a las 10:00",
                "INTENT: BOOK_APPOINTMENT\nEMPLOYEE_NAME: Juan Gómez\nSTART_AT: el próximo jueves a las 10:00\n"
                        + "CONFIDENCE: 0.85\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero para el jueves con Juan Gómez a las 10:00");

        assertThat(result.getReply()).contains("no está disponible");
        assertThat(result.getReply()).contains("¿Querés elegir otro horario?");
        assertThat(result.getReply()).doesNotContain("no tenemos un profesional disponible para ese servicio");
    }

    // TEST 11 (Resultado C): el profesional explícito existe y realiza el servicio, pero el
    // horario pedido cae fuera de su Schedule -> mensaje específico distinto del de "ocupado".
    @Test
    void explicitEmployeeOutsideScheduleGetsSpecificMessage() {
        String phone = "+595981900008";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte Premium", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte Premium", corte);
        stubEmployeeListing(juan);
        selectCortePremiumOnly(phone);

        when(appointmentService.isAvailable(eq(1L), eq(3L), eq(4L), any(Instant.class))).thenReturn(false);
        when(appointmentService.checkAvailability(eq(1L), eq(3L), eq(4L), any(Instant.class)))
                .thenReturn(AvailabilityCheck.unavailable(AvailabilityReason.OUTSIDE_SCHEDULE));

        stubAi("Quiero para el jueves con Juan Gómez a las 10:00",
                "INTENT: BOOK_APPOINTMENT\nEMPLOYEE_NAME: Juan Gómez\nSTART_AT: el próximo jueves a las 10:00\n"
                        + "CONFIDENCE: 0.85\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero para el jueves con Juan Gómez a las 10:00");

        assertThat(result.getReply()).contains("no atiende");
        assertThat(result.getReply()).contains("¿Querés ver otros horarios disponibles?");
    }

    // TEST 12 (Resultado D): el profesional explícito existe pero no realiza ese servicio ->
    // mensaje específico, distinto de "ocupado" y de "fuera de horario".
    @Test
    void explicitEmployeeCannotPerformServiceGetsSpecificMessage() {
        String phone = "+595981900009";
        existingCustomer(phone, "Cristian");
        Service corte = service(4L, "Corte Premium", new BigDecimal("65000"));
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte Premium", corte);
        stubEmployeeListing(juan);
        selectCortePremiumOnly(phone);

        when(appointmentService.isAvailable(eq(1L), eq(3L), eq(4L), any(Instant.class))).thenReturn(false);
        when(appointmentService.checkAvailability(eq(1L), eq(3L), eq(4L), any(Instant.class)))
                .thenReturn(AvailabilityCheck.unavailable(AvailabilityReason.EMPLOYEE_CANNOT_PERFORM_SERVICE));

        stubAi("Quiero para el jueves con Juan Gómez a las 10:00",
                "INTENT: BOOK_APPOINTMENT\nEMPLOYEE_NAME: Juan Gómez\nSTART_AT: el próximo jueves a las 10:00\n"
                        + "CONFIDENCE: 0.85\nREPLY: no importa");
        ConversationResponse result = conversationService.processChannelConversation(
                1L, phone, "Quiero para el jueves con Juan Gómez a las 10:00");

        assertThat(result.getReply()).contains("no realiza Corte Premium");
        assertThat(result.getReply()).contains("¿Querés ver qué profesionales están disponibles para ese servicio?");
    }

    // TEST 14: cuando el servicio ya se conoce, la disponibilidad se consulta con su duración real
    // (nunca el default de 30 minutos de una consulta sin servicio): serviceId siempre viaja al
    // pedir la lista de horarios.
    @Test
    void availabilityListAlwaysPassesKnownServiceIdNeverDefaultsToNoService() {
        String phone = "+595981900013";
        existingCustomer(phone, "Cristian");
        Service corteBarba = service(6L, "Corte Barba", new BigDecimal("45000"));
        Employee juan = employee(3L, "Juan", "Gómez", corteBarba);
        stubServiceLookup("Corte Barba", corteBarba);
        stubEmployeeListing(juan);

        stubAi("Corte Barba", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte Barba\nCONFIDENCE: 0.9\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "Corte Barba");

        stubAi("¿Qué horarios tienen?", "INTENT: CHECK_AVAILABILITY\nCONFIDENCE: 0.8\nREPLY: no importa");
        conversationService.processChannelConversation(1L, phone, "¿Qué horarios tienen?");

        verify(appointmentService, never()).findAvailableSlots(anyLong(), anyLong(), isNull(), any(LocalDate.class), anyInt());
        verify(appointmentService, org.mockito.Mockito.atLeastOnce())
                .findAvailableSlots(eq(1L), eq(3L), eq(6L), any(LocalDate.class), anyInt());
    }

    // ---------------------------------------------------------------------------------------
    // Selección de servicio por número: la numeración es la posición en el catálogo mostrado
    // (orden determinístico por nombre), se resuelve en Java y se conserva en ConversationState.
    // ---------------------------------------------------------------------------------------

    private static final String BOOK_INTENT = "INTENT: BOOK_APPOINTMENT\nCONFIDENCE: 0.6\nREPLY: no importa";

    private void stubCatalog(Long businessId, Service... services) {
        lenient().when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(businessId), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(services)));
        for (Service s : services) {
            lenient().when(serviceRepository.findByIdAndBusinessIdAndActiveTrue(s.getId(), businessId))
                    .thenReturn(Optional.of(s));
        }
    }

    /** El cliente pide reservar y recibe el catálogo numerado (única llamada a la IA del flujo). */
    private ConversationResponse showCatalog(String phone) {
        stubAi("Quiero reservar", BOOK_INTENT);
        return conversationService.processChannelConversation(1L, phone, "Quiero reservar");
    }

    @Test
    void catalogIsNumberedWithPricesInDeterministicOrderRegardlessOfRepositoryOrder() {
        String phone = "+595981555001";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        stubCatalog(1L, premium, barba);

        String reply = showCatalog(phone).getReply();

        assertThat(reply).contains("Claro 😊 Estos son nuestros servicios:");
        assertThat(reply).contains("1. Corte Barba — Gs. 45.000\n2. Corte Premium — Gs. 65.000");
        assertThat(reply).contains("¿Cuál te gustaría reservar?\nRespondé con el número de la opción o el nombre del servicio.");

        // Mismo catálogo devuelto en otro orden por la base => misma numeración.
        String otherPhone = "+595981555002";
        existingCustomer(otherPhone, "Ana");
        stubCatalog(1L, barba, premium);
        String reply2 = conversationService.processChannelConversation(1L, otherPhone, "Quiero reservar").getReply();
        assertThat(reply2).contains("1. Corte Barba — Gs. 45.000\n2. Corte Premium — Gs. 65.000");
    }

    @Test
    void numericReplySelectsServiceByShownPositionWithoutCallingAi() {
        String phone = "+595981555003";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        stubCatalog(1L, premium, barba);
        showCatalog(phone);

        ConversationResponse first = conversationService.processChannelConversation(1L, phone, "1");

        assertThat(first.getReply()).contains("¿Para cuándo te gustaría el turno?");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingServiceId()).isEqualTo(6L);
        assertThat(state.hasOfferedServices()).isFalse();
        verify(aiProvider, never()).generateResponse(anyString(), eq("1"));

        String otherPhone = "+595981555004";
        existingCustomer(otherPhone, "Ana");
        conversationService.processChannelConversation(1L, otherPhone, "Quiero reservar");
        conversationService.processChannelConversation(1L, otherPhone, "2.");
        assertThat(statesByKey.get(key(1L, otherPhone)).getPendingServiceId()).isEqualTo(4L);
        verify(aiProvider, never()).generateResponse(anyString(), eq("2."));
    }

    @Test
    void selectionByNameStillWorksWhileNumberedCatalogIsPending() {
        String phone = "+595981555005";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        stubCatalog(1L, premium, barba);
        showCatalog(phone);

        ConversationResponse result = conversationService.processChannelConversation(1L, phone, "Corte premium");

        assertThat(result.getReply()).contains("¿Para cuándo te gustaría el turno?");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingServiceId()).isEqualTo(4L);
        assertThat(state.hasOfferedServices()).isFalse();
        verify(aiProvider, never()).generateResponse(anyString(), eq("Corte premium"));
    }

    @Test
    void nonexistentOptionRepliesBrieflyAndShowsCatalogAgainKeepingDraft() {
        String phone = "+595981555006";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        stubCatalog(1L, premium, barba);
        showCatalog(phone);
        ConversationState state = statesByKey.get(key(1L, phone));
        state.setPendingEmployeeId(3L);

        for (String invalid : List.of("5", "0")) {
            ConversationResponse result = conversationService.processChannelConversation(1L, phone, invalid);
            assertThat(result.getReply()).contains("Esa opción no está disponible.");
            assertThat(result.getReply()).contains("1. Corte Barba — Gs. 45.000\n2. Corte Premium — Gs. 65.000");
            verify(aiProvider, never()).generateResponse(anyString(), eq(invalid));
        }
        ConversationState after = statesByKey.get(key(1L, phone));
        assertThat(after.getPendingServiceId()).isNull();
        assertThat(after.getPendingEmployeeId()).isEqualTo(3L);
        assertThat(after.hasOfferedServices()).isTrue();
    }

    @Test
    void numberOutsideServiceSelectionContextDoesNotSelectAService() {
        String phone = "+595981555007";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        stubCatalog(1L, premium, barba);

        // Sin catálogo mostrado: el "1" va a la IA como cualquier otro mensaje.
        stubAi("1", "INTENT: UNKNOWN\nCONFIDENCE: 0.3\nREPLY: ¿Me contás un poco más?");
        ConversationResponse noContext = conversationService.processChannelConversation(1L, phone, "1");
        assertThat(noContext.getReply()).contains("¿Me contás un poco más?");
        assertThat(statesByKey.get(key(1L, phone)).getPendingServiceId()).isNull();
        verify(aiProvider).generateResponse(anyString(), eq("1"));

        // Con servicio ya elegido el catálogo deja de estar pendiente: "2" no lo cambia.
        stubAi("Quiero reservar", BOOK_INTENT);
        String otherPhone = "+595981555008";
        existingCustomer(otherPhone, "Ana");
        conversationService.processChannelConversation(1L, otherPhone, "Quiero reservar");
        conversationService.processChannelConversation(1L, otherPhone, "1");
        stubAi("2", "INTENT: UNKNOWN\nCONFIDENCE: 0.3\nREPLY: ¿Para qué día?");
        conversationService.processChannelConversation(1L, otherPhone, "2");
        assertThat(statesByKey.get(key(1L, otherPhone)).getPendingServiceId()).isEqualTo(6L);
        verify(aiProvider).generateResponse(anyString(), eq("2"));
    }

    @Test
    void optionStaysBoundToShownServiceEvenIfCatalogChangedButIsRefusedIfServiceWasDeactivated() {
        String phone = "+595981555009";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        stubCatalog(1L, premium, barba);
        showCatalog(phone);

        // Se agrega "Alisado": ahora sería la opción 1 si se recalculara, pero el cliente vio otra cosa.
        Service alisado = service(9L, "Alisado", new BigDecimal("90000"));
        stubCatalog(1L, premium, barba, alisado);
        conversationService.processChannelConversation(1L, phone, "1");
        assertThat(statesByKey.get(key(1L, phone)).getPendingServiceId()).isEqualTo(6L);

        // Otro cliente: el servicio ofrecido como opción 1 se desactiva antes de responder.
        String otherPhone = "+595981555010";
        existingCustomer(otherPhone, "Ana");
        stubCatalog(1L, premium, barba);
        conversationService.processChannelConversation(1L, otherPhone, "Quiero reservar");
        when(serviceRepository.findByIdAndBusinessIdAndActiveTrue(6L, 1L)).thenReturn(Optional.empty());
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        eq(1L), eq(""), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(premium)));

        ConversationResponse result = conversationService.processChannelConversation(1L, otherPhone, "1");

        assertThat(result.getReply()).contains("Esa opción no está disponible.");
        assertThat(result.getReply()).contains("1. Corte Premium — Gs. 65.000");
        assertThat(result.getReply()).doesNotContain("Corte Barba");
        ConversationState state = statesByKey.get(key(1L, otherPhone));
        assertThat(state.getPendingServiceId()).isNull();
        // La numeración vuelve a quedar guardada para la lista actualizada.
        assertThat(state.offeredServiceIdList()).containsExactly(4L);
    }

    @Test
    void numericSelectionIsIsolatedBetweenBusinesses() {
        String phone = "+595981555011";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        stubCatalog(1L, premium, barba);
        showCatalog(phone);

        Business other = new Business();
        other.setId(2L);
        other.setName("Otra Barbería");
        other.setTimezone("America/Asuncion");
        lenient().when(businessRepository.findByIdAndActiveTrue(2L)).thenReturn(Optional.of(other));
        Service foreign = service(20L, "Afeitado", new BigDecimal("30000"));
        foreign.setBusiness(other);
        stubCatalog(2L, foreign);

        // Mismo teléfono en otro negocio: no hay catálogo pendiente allí, el "1" no se interpreta.
        stubAi("1", "INTENT: UNKNOWN\nCONFIDENCE: 0.3\nREPLY: ¿Me contás más?");
        conversationService.processChannelConversation(2L, phone, "1");

        assertThat(statesByKey.get(key(2L, phone)).getPendingServiceId()).isNull();
        verify(serviceRepository, never()).findByIdAndBusinessIdAndActiveTrue(eq(6L), eq(2L));
        verify(serviceRepository, never()).findByIdAndBusinessIdAndActiveTrue(eq(20L), eq(1L));
        // El estado del negocio 1 sigue intacto.
        assertThat(statesByKey.get(key(1L, phone)).offeredServiceIdList()).containsExactly(6L, 4L);
    }

    @Test
    void fullBookingCompletesUsingNumericServiceSelection() {
        String phone = "+595981555012";
        existingCustomer(phone, "Cristian");
        Service premium = service(4L, "Corte Premium", new BigDecimal("65000"));
        Service barba = service(6L, "Corte Barba", new BigDecimal("45000"));
        Employee juan = employee(3L, "Juan", "Gómez", barba);
        stubCatalog(1L, premium, barba);
        stubEmployeeListing(juan);
        showCatalog(phone);

        conversationService.processChannelConversation(1L, phone, "1");

        stubAi("mañana a las 14", "INTENT: BOOK_APPOINTMENT\nSTART_AT: mañana a las 14\nCONFIDENCE: 0.9\n"
                + "REPLY: no importa");
        ConversationResponse proposal = conversationService.processChannelConversation(1L, phone, "mañana a las 14");
        assertThat(proposal.getReply()).contains("Corte Barba").contains("¿Confirmás?");

        AppointmentResponse response = new AppointmentResponse();
        response.setId(901L);
        response.setServiceName("Corte Barba");
        response.setEmployeeName("Juan Gómez");
        response.setCustomerName("Cristian");
        response.setStartAt(Instant.now().plus(1, ChronoUnit.DAYS));
        when(appointmentService.create(eq(1L), any())).thenReturn(response);

        ConversationResponse confirmed = conversationService.processChannelConversation(1L, phone, "sí");

        assertThat(confirmed.getAppointmentId()).isEqualTo(901L);
        ArgumentCaptor<CreateAppointmentRequest> captor = ArgumentCaptor.forClass(CreateAppointmentRequest.class);
        verify(appointmentService).create(eq(1L), captor.capture());
        assertThat(captor.getValue().getServiceId()).isEqualTo(6L);
        assertThat(captor.getValue().getEmployeeId()).isEqualTo(3L);
        // "1" y "sí" no llegaron a la IA.
        verify(aiProvider, never()).generateResponse(anyString(), eq("1"));
        verify(aiProvider, never()).generateResponse(anyString(), eq("sí"));
    }


    // ---------------------------------------------------------------------------------------
    // GS-BOT-002: cancelación y reprogramación seguras (propiedad, confirmación explícita,
    // respuesta construida con el resultado real, nunca con el REPLY de la IA).
    // ---------------------------------------------------------------------------------------

    private static final String CANCEL_MSG = "Quiero cancelar mi turno";
    private static final String RESCHEDULE_MSG = "Quiero cambiar mi turno para mañana a las 14";
    /** El REPLY de la IA afirma éxito y trae un APPOINTMENT_ID ajeno: ambos deben ignorarse. */
    private static final String AI_CANCEL = "INTENT: CANCEL_APPOINTMENT\nAPPOINTMENT_ID: 999\nCONFIDENCE: 0.9\n"
            + "REPLY: Listo, ya cancelé tu cita";
    private static final String AI_RESCHEDULE = "INTENT: RESCHEDULE_APPOINTMENT\nAPPOINTMENT_ID: 999\n"
            + "START_AT: mañana a las 14\nCONFIDENCE: 0.9\nREPLY: Listo, ya reprogramé tu cita";

    private AppointmentResponse apptResponse(Long id, Long customerId, String serviceName, Instant startAt,
                                              AppointmentStatus status) {
        AppointmentResponse response = new AppointmentResponse();
        response.setId(id);
        response.setBusinessId(1L);
        response.setCustomerId(customerId);
        response.setServiceName(serviceName);
        response.setEmployeeName("Juan Gómez");
        response.setStartAt(startAt);
        response.setStatus(status);
        return response;
    }

    private Instant daysAhead(int days, int hour) {
        return ZonedDateTime.of(LocalDate.now(ASUNCION).plusDays(days), LocalTime.of(hour, 0), ASUNCION).toInstant();
    }

    /** Stubs de las citas futuras propias del cliente (lista + lookup individual). */
    private void stubOwnAppointments(Customer customer, AppointmentResponse... appointments) {
        when(appointmentService.findUpcomingForCustomer(1L, customer.getId(), 5)).thenReturn(List.of(appointments));
        for (AppointmentResponse a : appointments) {
            lenient().when(appointmentService.findModifiableForCustomer(1L, customer.getId(), a.getId()))
                    .thenReturn(Optional.of(a));
        }
    }

    private ConversationResponse say(String phone, String message) {
        return conversationService.processChannelConversation(1L, phone, message);
    }

    @Test
    void cancelOwnAppointmentRequiresExplicitConfirmationAndRepliesFromPersistedResult() {
        String phone = "+595981600001";
        Customer customer = existingCustomer(phone, "Cristian");
        AppointmentResponse own = apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14),
                AppointmentStatus.CONFIRMED);
        stubOwnAppointments(customer, own);
        stubAi(CANCEL_MSG, AI_CANCEL);

        ConversationResponse question = say(phone, CANCEL_MSG);

        assertThat(question.getReply()).contains("Corte Premium").contains("14:00").contains("¿Querés cancelarla?");
        assertThat(question.getReply()).doesNotContain("Listo, ya cancelé");
        assertThat(question.getAppointmentId()).isNull();
        assertThat(statesByKey.get(key(1L, phone)).getStage()).isEqualTo(ConversationStage.AWAITING_CANCEL_CONFIRM);
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());

        when(appointmentService.cancelForCustomer(1L, customer.getId(), 50L))
                .thenReturn(apptResponse(50L, customer.getId(), "Corte Premium", own.getStartAt(),
                        AppointmentStatus.CANCELLED));
        ConversationResponse done = say(phone, "sí");

        assertThat(done.getReply()).contains("cancelé tu reserva").contains("Corte Premium");
        assertThat(done.getAppointmentId()).isEqualTo(50L);
        assertThat(done.getIntent()).isEqualTo(ConversationIntent.CANCEL_APPOINTMENT);
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.hasPendingOperation()).isFalse();
        assertThat(state.getStage()).isEqualTo(ConversationStage.COLLECTING);
        verify(appointmentService, never()).cancelForCustomer(eq(1L), anyLong(), eq(999L));
        verify(appointmentService, never()).cancel(anyLong(), anyLong());
        verify(aiProvider, never()).generateResponse(anyString(), eq("sí"));
    }

    @Test
    void cancelNeverTouchesAnotherCustomersAppointmentEvenIfAiReturnsItsId() {
        String phone = "+595981600002";
        Customer customer = existingCustomer(phone, "Cristian");
        // La cita 999 es de otra persona: no aparece entre las citas propias del cliente.
        when(appointmentService.findUpcomingForCustomer(1L, customer.getId(), 5)).thenReturn(List.of());
        stubAi(CANCEL_MSG, AI_CANCEL);

        ConversationResponse result = say(phone, CANCEL_MSG);

        assertThat(result.getReply()).contains("No encontré ninguna reserva");
        assertThat(result.getReply()).doesNotContain("Listo, ya cancelé");
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());
        verify(appointmentService, never()).cancel(anyLong(), anyLong());
        assertThat(statesByKey.get(key(1L, phone)).hasPendingOperation()).isFalse();
    }

    @Test
    void cancelRejectedByServiceLayerForForeignAppointmentDoesNotClaimSuccess() {
        String phone = "+595981600003";
        Customer customer = existingCustomer(phone, "Cristian");
        AppointmentResponse own = apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14),
                AppointmentStatus.CONFIRMED);
        stubOwnAppointments(customer, own);
        stubAi(CANCEL_MSG, AI_CANCEL);
        say(phone, CANCEL_MSG);
        when(appointmentService.cancelForCustomer(1L, customer.getId(), 50L))
                .thenThrow(new AppointmentNotFoundException("no es tuya"));

        ConversationResponse result = say(phone, "sí");

        assertThat(result.getReply()).contains("ya no se puede modificar");
        assertThat(result.getReply()).doesNotContain("cancelé");
        assertThat(result.getAppointmentId()).isNull();
        assertThat(statesByKey.get(key(1L, phone)).hasPendingOperation()).isFalse();
    }

    @Test
    void severalUpcomingAppointmentsAskTheCustomerToChooseInsteadOfPickingOne() {
        String phone = "+595981600004";
        Customer customer = existingCustomer(phone, "Cristian");
        AppointmentResponse first = apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14),
                AppointmentStatus.CONFIRMED);
        AppointmentResponse second = apptResponse(51L, customer.getId(), "Corte Barba", daysAhead(2, 16),
                AppointmentStatus.CONFIRMED);
        stubOwnAppointments(customer, first, second);
        stubAi(CANCEL_MSG, AI_CANCEL);

        ConversationResponse list = say(phone, CANCEL_MSG);

        assertThat(list.getReply()).contains("1. Corte Premium").contains("2. Corte Barba")
                .contains("¿Cuál querés cancelar?");
        assertThat(statesByKey.get(key(1L, phone)).getStage())
                .isEqualTo(ConversationStage.AWAITING_APPOINTMENT_CHOICE);
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());

        ConversationResponse invalid = say(phone, "7");
        assertThat(invalid.getReply()).contains("Esa opción no es válida").contains("2. Corte Barba");
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());

        ConversationResponse chosen = say(phone, "2");
        assertThat(chosen.getReply()).contains("Corte Barba").contains("¿Querés cancelarla?");

        when(appointmentService.cancelForCustomer(1L, customer.getId(), 51L))
                .thenReturn(apptResponse(51L, customer.getId(), "Corte Barba", second.getStartAt(),
                        AppointmentStatus.CANCELLED));
        ConversationResponse done = say(phone, "dale");
        assertThat(done.getAppointmentId()).isEqualTo(51L);
        verify(appointmentService, never()).cancelForCustomer(eq(1L), eq(customer.getId()), eq(50L));
    }

    @Test
    void negativeReplyDiscardsPendingCancellationWithoutModifyingAnything() {
        String phone = "+595981600005";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14),
                AppointmentStatus.CONFIRMED));
        stubAi(CANCEL_MSG, AI_CANCEL);
        say(phone, CANCEL_MSG);

        ConversationResponse result = say(phone, "no");

        assertThat(result.getReply()).contains("no hice ningún cambio");
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.hasPendingOperation()).isFalse();
        assertThat(state.getStage()).isEqualTo(ConversationStage.COLLECTING);
    }

    @Test
    void ambiguousOrConditionalRepliesNeverExecuteCancellation() {
        String phone = "+595981600006";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14),
                AppointmentStatus.CONFIRMED));
        stubAi(CANCEL_MSG, AI_CANCEL);
        say(phone, CANCEL_MSG);

        for (String ambiguous : List.of("no sé", "Sí, pero a las 17", "Confirmo, aunque prefiero mañana",
                "No, mejor el viernes", "quizás")) {
            ConversationResponse result = say(phone, ambiguous);
            assertThat(result.getReply()).contains("Todavía no cancelé nada").contains("¿Querés cancelarla?");
            assertThat(statesByKey.get(key(1L, phone)).getStage()).isEqualTo(ConversationStage.AWAITING_CANCEL_CONFIRM);
        }
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());
    }

    @Test
    void expiredPendingCancellationIsNeverExecuted() {
        String phone = "+595981600007";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14),
                AppointmentStatus.CONFIRMED));
        stubAi(CANCEL_MSG, AI_CANCEL);
        say(phone, CANCEL_MSG);
        backdateState(1L, phone, Duration.ofMinutes(45));

        ConversationResponse result = say(phone, "sí");

        assertThat(result.getReply()).contains("ya venció");
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());
        assertThat(statesByKey.get(key(1L, phone)).hasPendingOperation()).isFalse();
    }

    @Test
    void alreadyCancelledOrIneligibleAppointmentIsReportedNotConfirmedAsSuccess() {
        String phone = "+595981600008";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14),
                AppointmentStatus.CONFIRMED));
        stubAi(CANCEL_MSG, AI_CANCEL);
        say(phone, CANCEL_MSG);
        when(appointmentService.cancelForCustomer(1L, customer.getId(), 50L))
                .thenThrow(new AppointmentNotModifiableException("ya cancelada"));

        ConversationResponse result = say(phone, "sí");

        assertThat(result.getReply()).contains("ya no se puede modificar").doesNotContain("cancelé");
        assertThat(result.getAppointmentId()).isNull();
    }

    @Test
    void persistenceErrorWhileCancellingNeverReportsSuccess() {
        String phone = "+595981600009";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14),
                AppointmentStatus.CONFIRMED));
        stubAi(CANCEL_MSG, AI_CANCEL);
        say(phone, CANCEL_MSG);
        when(appointmentService.cancelForCustomer(1L, customer.getId(), 50L))
                .thenThrow(new IllegalStateException("db down"));

        ConversationResponse result = say(phone, "sí");

        assertThat(result.getReply()).contains("No pude completar el cambio").doesNotContain("cancelé")
                .doesNotContain("db down");
        assertThat(result.getAppointmentId()).isNull();
        assertThat(statesByKey.get(key(1L, phone)).hasPendingOperation()).isFalse();
    }

    @Test
    void cancelFlowKeepsNewBookingDraftSeparateAndResetClearsPendingOperation() {
        String phone = "+595981600010";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14),
                AppointmentStatus.CONFIRMED));
        ConversationState seeded = new ConversationState();
        seeded.setBusinessId(1L);
        seeded.setCustomerPhone(phone);
        seeded.setPendingServiceId(4L);
        statesByKey.put(key(1L, phone), seeded);
        stubAi("Necesito anular mi reserva", AI_CANCEL);

        say(phone, "Necesito anular mi reserva");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.hasPendingOperation()).isTrue();
        assertThat(state.getPendingServiceId()).isEqualTo(4L);

        say(phone, "/reset");

        assertThat(state.hasPendingOperation()).isFalse();
        assertThat(state.getPendingServiceId()).isNull();
        assertThat(state.getStage()).isEqualTo(ConversationStage.COLLECTING);
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());
    }

    @Test
    void rescheduleOwnAppointmentChecksAvailabilityConfirmsAndRepliesFromPersistedResult() {
        String phone = "+595981600011";
        Customer customer = existingCustomer(phone, "Cristian");
        AppointmentResponse own = apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(3, 10),
                AppointmentStatus.CONFIRMED);
        stubOwnAppointments(customer, own);
        when(appointmentService.checkRescheduleForCustomer(eq(1L), eq(customer.getId()), eq(50L), any(Instant.class)))
                .thenReturn(AvailabilityCheck.AVAILABLE);
        stubAi(RESCHEDULE_MSG, AI_RESCHEDULE);

        ConversationResponse proposal = say(phone, RESCHEDULE_MSG);

        assertThat(proposal.getReply()).contains("Corte Premium").contains("¿Querés pasarla a")
                .contains("mañana a las 14:00");
        assertThat(proposal.getReply()).doesNotContain("Listo, ya reprogramé");
        verify(appointmentService, never()).rescheduleForCustomer(anyLong(), anyLong(), anyLong(), any());
        verify(appointmentService, never()).reschedule(anyLong(), anyLong(), any());
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_RESCHEDULE_CONFIRM);
        Instant proposed = state.getPendingOperationNewStartAt();
        assertThat(proposed).isEqualTo(daysAhead(1, 14));

        when(appointmentService.rescheduleForCustomer(1L, customer.getId(), 50L, proposed))
                .thenReturn(apptResponse(50L, customer.getId(), "Corte Premium", proposed,
                        AppointmentStatus.CONFIRMED));
        ConversationResponse done = say(phone, "sí");

        assertThat(done.getReply()).contains("reprogramé tu reserva").contains("14:00");
        assertThat(done.getAppointmentId()).isEqualTo(50L);
        assertThat(state.hasPendingOperation()).isFalse();
        verify(appointmentService, never()).rescheduleForCustomer(eq(1L), anyLong(), eq(999L), any());
    }

    @Test
    void rescheduleOfForeignAppointmentIsRejectedEvenIfIdIsKnown() {
        String phone = "+595981600012";
        Customer customer = existingCustomer(phone, "Cristian");
        // Sin citas propias: el id 999 que devuelve la IA nunca se usa.
        when(appointmentService.findUpcomingForCustomer(1L, customer.getId(), 5)).thenReturn(List.of());
        stubAi(RESCHEDULE_MSG, AI_RESCHEDULE);

        ConversationResponse result = say(phone, RESCHEDULE_MSG);

        assertThat(result.getReply()).contains("No encontré ninguna reserva").doesNotContain("reprogramé");
        verify(appointmentService, never()).rescheduleForCustomer(anyLong(), anyLong(), anyLong(), any());
        verify(appointmentService, never()).reschedule(anyLong(), anyLong(), any());

        // Y aunque la propiedad cambiara entre la propuesta y el "sí", la capa de servicio la rechaza.
        AppointmentResponse own = apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(3, 10),
                AppointmentStatus.CONFIRMED);
        stubOwnAppointments(customer, own);
        lenient().when(appointmentService.checkRescheduleForCustomer(anyLong(), anyLong(), anyLong(), any()))
                .thenReturn(AvailabilityCheck.AVAILABLE);
        // Se re-stubea la lista para la segunda conversación del mismo cliente.
        say(phone, RESCHEDULE_MSG);
        when(appointmentService.rescheduleForCustomer(eq(1L), eq(customer.getId()), eq(50L), any()))
                .thenThrow(new AppointmentNotFoundException("ajena"));
        ConversationResponse rejected = say(phone, "sí");
        assertThat(rejected.getReply()).contains("ya no se puede modificar").doesNotContain("reprogramé");
        assertThat(rejected.getAppointmentId()).isNull();
    }

    @Test
    void yesWithTimeChangeDoesNotExecuteThePreviousRescheduleProposal() {
        String phone = "+595981600013";
        Customer customer = existingCustomer(phone, "Cristian");
        AppointmentResponse own = apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(3, 10),
                AppointmentStatus.CONFIRMED);
        stubOwnAppointments(customer, own);
        when(appointmentService.checkRescheduleForCustomer(eq(1L), eq(customer.getId()), eq(50L), any(Instant.class)))
                .thenReturn(AvailabilityCheck.AVAILABLE);
        stubAi(RESCHEDULE_MSG, AI_RESCHEDULE);
        say(phone, RESCHEDULE_MSG);
        // Es solo una hora con muletillas: se resuelve sin la IA.
        ConversationResponse result = say(phone, "Sí, pero a las 17");

        assertThat(result.getReply()).contains("¿Querés pasarla a").contains("17:00");
        verify(appointmentService, never()).rescheduleForCustomer(anyLong(), anyLong(), anyLong(), any());
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_RESCHEDULE_CONFIRM);
        assertThat(state.getPendingOperationNewStartAt()).isEqualTo(daysAhead(1, 17));

        // Un "no, mejor el viernes" tampoco ejecuta ni descarta en silencio: propone el viernes a la
        // hora que ya se había elegido, aunque la IA no extraiga la fecha.
        stubAi("No, mejor el viernes", "INTENT: RESCHEDULE_APPOINTMENT\nSTART_AT: NONE\nCONFIDENCE: 0.6\nREPLY: ok");
        ConversationResponse changed = say(phone, "No, mejor el viernes");
        assertThat(changed.getReply()).contains("¿Querés pasarla a").contains("17:00");
        assertThat(state.getPendingOperationNewStartAt().atZone(ASUNCION).getDayOfWeek())
                .isEqualTo(java.time.DayOfWeek.FRIDAY);
        verify(appointmentService, never()).rescheduleForCustomer(anyLong(), anyLong(), anyLong(), any());
    }

    @Test
    void rescheduleNegativeReplyLeavesAppointmentUntouched() {
        String phone = "+595981600014";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(3, 10),
                AppointmentStatus.CONFIRMED));
        when(appointmentService.checkRescheduleForCustomer(anyLong(), anyLong(), anyLong(), any()))
                .thenReturn(AvailabilityCheck.AVAILABLE);
        stubAi(RESCHEDULE_MSG, AI_RESCHEDULE);
        say(phone, RESCHEDULE_MSG);

        ConversationResponse result = say(phone, "no");

        assertThat(result.getReply()).contains("no hice ningún cambio");
        verify(appointmentService, never()).rescheduleForCustomer(anyLong(), anyLong(), anyLong(), any());
        assertThat(statesByKey.get(key(1L, phone)).hasPendingOperation()).isFalse();
    }

    @Test
    void busySlotAtProposalAndSlotTakenAtConfirmationAskForAnotherTimeWithoutClaimingSuccess() {
        String phone = "+595981600015";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(3, 10),
                AppointmentStatus.CONFIRMED));
        when(appointmentService.checkRescheduleForCustomer(anyLong(), anyLong(), anyLong(), any()))
                .thenReturn(AvailabilityCheck.unavailable(AvailabilityReason.OVERLAPPING))
                .thenReturn(AvailabilityCheck.AVAILABLE);
        stubAi(RESCHEDULE_MSG, AI_RESCHEDULE);

        ConversationResponse busy = say(phone, RESCHEDULE_MSG);
        assertThat(busy.getReply()).contains("ya está ocupado");
        assertThat(statesByKey.get(key(1L, phone)).getStage()).isEqualTo(ConversationStage.AWAITING_RESCHEDULE_TIME);

        stubAi("a las 15 mañana", "INTENT: RESCHEDULE_APPOINTMENT\nSTART_AT: mañana a las 15\nCONFIDENCE: 0.8\nREPLY: ok");
        ConversationResponse proposal = say(phone, "a las 15 mañana");
        assertThat(proposal.getReply()).contains("¿Querés pasarla a").contains("15:00");

        // Entre la propuesta y el "sí" alguien más tomó el horario.
        when(appointmentService.rescheduleForCustomer(anyLong(), anyLong(), anyLong(), any()))
                .thenThrow(new BusinessException("La cita se superpone con otra cita existente del empleado"));
        ConversationResponse taken = say(phone, "sí");

        assertThat(taken.getReply()).contains("acaba de dejar de estar disponible").doesNotContain("reprogramé");
        assertThat(taken.getAppointmentId()).isNull();
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_RESCHEDULE_TIME);
        assertThat(state.getPendingOperationNewStartAt()).isNull();
    }

    @Test
    void persistenceErrorWhileReschedulingNeverReportsSuccess() {
        String phone = "+595981600016";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(3, 10),
                AppointmentStatus.CONFIRMED));
        when(appointmentService.checkRescheduleForCustomer(anyLong(), anyLong(), anyLong(), any()))
                .thenReturn(AvailabilityCheck.AVAILABLE);
        stubAi(RESCHEDULE_MSG, AI_RESCHEDULE);
        say(phone, RESCHEDULE_MSG);
        when(appointmentService.rescheduleForCustomer(anyLong(), anyLong(), anyLong(), any()))
                .thenThrow(new IllegalStateException("db down"));

        ConversationResponse result = say(phone, "sí");

        assertThat(result.getReply()).contains("No pude completar el cambio").doesNotContain("reprogramé");
        assertThat(result.getAppointmentId()).isNull();
    }

    // ---------------------------------------------------------------------------------------
    // GS-BOT-003: menú principal numerado
    // ---------------------------------------------------------------------------------------

    private static final String AI_GREETING = "INTENT: GREETING\nCONFIDENCE: 0.9\nREPLY: hola";

    private ConversationResponse greet(String phone) {
        stubAi("Hola", AI_GREETING);
        return say(phone, "Hola");
    }

    @Test
    void greetingShowsWelcomeMenuWithDynamicBusinessName() {
        business.setName("Barbería Don Pepe");

        ConversationResponse result = greet("+595981700001");

        assertThat(result.getReply()).isEqualTo("Hola 👋 Soy el asistente virtual de Barbería Don Pepe.\n\n"
                + "¿En qué puedo ayudarte?\n\n"
                + "1. 📅 Reservar un turno\n"
                + "2. ❌ Cancelar un turno\n"
                + "3. 🔄 Cambiar un turno\n"
                + "4. ℹ️ Información del negocio\n\n"
                + "Respondé con el número de la opción o escribí lo que necesitás.\n\n"
                + "Por ejemplo: \"1\" o \"quiero un turno mañana a las 15\"");
        assertThat(statesByKey.get(key(1L, "+595981700001")).isMenuPending()).isTrue();
    }

    @Test
    void menuOption1StartsBookingAndShowsNumberedCatalogWithoutCallingAi() {
        String phone = "+595981700002";
        stubCatalog(1L, service(4L, "Corte Premium", new BigDecimal("65000")),
                service(6L, "Corte Barba", new BigDecimal("45000")));
        greet(phone);

        ConversationResponse result = say(phone, "1");

        assertThat(result.getReply()).contains("1. Corte Barba — Gs. 45.000").contains("2. Corte Premium");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.isMenuPending()).isFalse();
        assertThat(state.offeredServiceIdList()).containsExactly(6L, 4L);
        verify(aiProvider, never()).generateResponse(anyString(), eq("1"));
    }

    @Test
    void menuOptions2And3StartCancellationAndRescheduleThroughTheSecureFlows() {
        String phone = "+595981700003";
        Customer customer = existingCustomer(phone, "Cristian");
        AppointmentResponse own = apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(2, 14),
                AppointmentStatus.CONFIRMED);
        stubOwnAppointments(customer, own);
        greet(phone);

        ConversationResponse cancel = say(phone, "2.");
        assertThat(cancel.getReply()).contains("Corte Premium").contains("¿Querés cancelarla?");
        assertThat(statesByKey.get(key(1L, phone)).getStage()).isEqualTo(ConversationStage.AWAITING_CANCEL_CONFIRM);
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());

        say(phone, "no");
        say(phone, "/reset");
        greet(phone);
        when(appointmentService.findUpcomingForCustomer(1L, customer.getId(), 5)).thenReturn(List.of(own));

        ConversationResponse reschedule = say(phone, "3)");
        assertThat(reschedule.getReply()).contains(
                "Tu reserva es de Corte Premium con Juan Gómez el ");
        assertThat(reschedule.getReply()).contains(" a las 14:00.\n\n"
                + "¿Para cuándo querés moverla?\n\n"
                + "Decime el día y la hora. Por ejemplo:\n"
                + "- \"Mañana a las 15\"\n"
                + "- \"El viernes a las 14\"\n"
                + "- \"El mismo día a las 15\" (solo cambia la hora)");
        assertThat(statesByKey.get(key(1L, phone)).getStage()).isEqualTo(ConversationStage.AWAITING_RESCHEDULE_TIME);
        verify(appointmentService, never()).rescheduleForCustomer(anyLong(), anyLong(), anyLong(), any());
        verify(aiProvider, never()).generateResponse(anyString(), eq("2."));
        verify(aiProvider, never()).generateResponse(anyString(), eq("3)"));
    }

    @Test
    void menuOptions2And3ForUnknownCustomerReportNoAppointments() {
        String phone = "+595981700004";
        greet(phone);

        ConversationResponse result = say(phone, "2");

        assertThat(result.getReply()).contains("No encontré ninguna reserva");
        verify(appointmentService, never()).findUpcomingForCustomer(anyLong(), anyLong(), anyInt());
    }

    @Test
    void menuOption4ShowsRealBusinessInfoAndOmitsMissingFields() {
        String phone = "+595981700005";
        business.setAddress("Av. España 1234, Asunción");
        business.setPhone("+595 21 555 000");
        Employee juan = employee(3L, "Juan", "Gómez");
        Employee ana = employee(8L, "Ana", "Paz");
        lenient().when(scheduleRepository.findActiveByBusiness(1L, null, null)).thenReturn(List.of(
                schedule(juan, DayOfWeek.MONDAY, 8, 12), schedule(juan, DayOfWeek.MONDAY, 14, 18),
                schedule(ana, DayOfWeek.MONDAY, 9, 13),
                schedule(juan, DayOfWeek.TUESDAY, 8, 12), schedule(juan, DayOfWeek.TUESDAY, 14, 18),
                schedule(ana, DayOfWeek.TUESDAY, 9, 13),
                schedule(juan, DayOfWeek.SATURDAY, 9, 13)));
        greet(phone);

        ConversationResponse result = say(phone, "4");

        assertThat(result.getReply()).contains("Peluquería Elegance").contains("Dirección: Av. España 1234, Asunción")
                .contains("Teléfono: +595 21 555 000")
                .contains("Lunes y martes: 08:00 a 13:00 y 14:00 a 18:00")
                .contains("Sábado: 09:00 a 13:00")
                .contains("menú");
        assertThat(result.getReply()).doesNotContain("Domingo").doesNotContain("@");
        verify(aiProvider, never()).generateResponse(anyString(), eq("4"));

        // Sin dirección, teléfono ni horarios configurados: se omiten o se indican como no disponibles.
        String other = "+595981700006";
        business.setAddress(null);
        business.setPhone(" ");
        lenient().when(scheduleRepository.findActiveByBusiness(1L, null, null)).thenReturn(List.of());
        say(other, "Hola");
        ConversationResponse bare = say(other, "4");
        assertThat(bare.getReply()).doesNotContain("Dirección").doesNotContain("Teléfono")
                .contains("Horarios de atención: no disponibles");
    }

    private Schedule schedule(Employee employee, DayOfWeek day, int fromHour, int toHour) {
        Schedule schedule = new Schedule();
        schedule.setEmployee(employee);
        schedule.setDayOfWeek(day);
        schedule.setStartTime(LocalTime.of(fromHour, 0));
        schedule.setEndTime(LocalTime.of(toHour, 0));
        return schedule;
    }

    @Test
    void naturalLanguageStillWorksWhileMenuIsPending() {
        String phone = "+595981700007";
        stubCatalog(1L, service(4L, "Corte Premium", new BigDecimal("65000")));
        greet(phone);
        stubAi("Quiero reservar", BOOK_INTENT);

        ConversationResponse result = say(phone, "Quiero reservar");

        assertThat(result.getReply()).contains("1. Corte Premium");
        assertThat(statesByKey.get(key(1L, phone)).isMenuPending()).isFalse();
    }

    @Test
    void invalidMenuOptionShowsMenuAgainWithoutRunningAnyOperation() {
        String phone = "+595981700008";
        greet(phone);

        ConversationResponse result = say(phone, "9");

        assertThat(result.getReply()).contains("Esa opción no es válida").contains("4. ℹ️ Información del negocio");
        assertThat(statesByKey.get(key(1L, phone)).isMenuPending()).isTrue();
        verify(aiProvider, never()).generateResponse(anyString(), eq("9"));
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());
    }

    @Test
    void serviceNumbersAfterMenuOption1AreServiceSelectionsNotMenuOptions() {
        String phone = "+595981700009";
        stubCatalog(1L, service(4L, "Corte Premium", new BigDecimal("65000")),
                service(6L, "Corte Barba", new BigDecimal("45000")));
        greet(phone);
        say(phone, "1");

        ConversationResponse result = say(phone, "2");

        assertThat(result.getReply()).contains("¿Para cuándo te gustaría el turno?");
        assertThat(statesByKey.get(key(1L, phone)).getPendingServiceId()).isEqualTo(4L);
    }

    @Test
    void appointmentNumbersAfterMenuOption2AreAppointmentChoicesNotMenuOptions() {
        String phone = "+595981700010";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer,
                apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14), AppointmentStatus.CONFIRMED),
                apptResponse(51L, customer.getId(), "Corte Barba", daysAhead(2, 16), AppointmentStatus.CONFIRMED));
        greet(phone);
        assertThat(say(phone, "2").getReply()).contains("¿Cuál querés cancelar?");

        ConversationResponse result = say(phone, "2");

        assertThat(result.getReply()).contains("Corte Barba").contains("¿Querés cancelarla?");
        assertThat(statesByKey.get(key(1L, phone)).getPendingOperationAppointmentId()).isEqualTo(51L);
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());
    }

    @Test
    void menuCommandDuringPendingCancellationKeepsStateAndNumbersNeverStartAnotherOperation() {
        String phone = "+595981700011";
        Customer customer = existingCustomer(phone, "Cristian");
        AppointmentResponse own = apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14),
                AppointmentStatus.CONFIRMED);
        stubOwnAppointments(customer, own);
        stubAi(CANCEL_MSG, AI_CANCEL);
        say(phone, CANCEL_MSG);

        ConversationResponse menu = say(phone, "menú");

        assertThat(menu.getReply()).contains("no la descarté").doesNotContain("1. 📅");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_CANCEL_CONFIRM);
        assertThat(state.isMenuPending()).isFalse();

        // "1" no inicia una reserva: sigue siendo una respuesta ambigua a la cancelación pendiente.
        ConversationResponse number = say(phone, "1");
        assertThat(number.getReply()).contains("Todavía no cancelé nada");
        verify(appointmentService, never()).cancelForCustomer(anyLong(), anyLong(), anyLong());

        // El "sí" posterior sigue confirmando la misma cancelación.
        when(appointmentService.cancelForCustomer(1L, customer.getId(), 50L))
                .thenReturn(apptResponse(50L, customer.getId(), "Corte Premium", own.getStartAt(),
                        AppointmentStatus.CANCELLED));
        assertThat(say(phone, "sí").getAppointmentId()).isEqualTo(50L);
    }

    @Test
    void menuCommandDuringBookingDraftOrNumberedCatalogPreservesThem() {
        String phone = "+595981700012";
        stubCatalog(1L, service(4L, "Corte Premium", new BigDecimal("65000")),
                service(6L, "Corte Barba", new BigDecimal("45000")));
        stubAi("Quiero reservar", BOOK_INTENT);
        say(phone, "Quiero reservar");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.offeredServiceIdList()).containsExactly(6L, 4L);

        assertThat(say(phone, "Menu").getReply()).contains("no la descarté");
        assertThat(state.offeredServiceIdList()).containsExactly(6L, 4L);
        assertThat(state.isMenuPending()).isFalse();

        // Con el catálogo pendiente, "1" es el servicio 1 (no la opción 1 del menú).
        say(phone, "1");
        assertThat(state.getPendingServiceId()).isEqualTo(6L);

        // Un saludo con borrador en curso no reinicia ni muestra el menú.
        ConversationResponse greeting = greet(phone);
        assertThat(greeting.getReply()).doesNotContain("1. 📅");
        assertThat(state.getPendingServiceId()).isEqualTo(6L);
    }

    @Test
    void menuCommandInACleanConversationShowsMenuAndEnablesMenuNumbers() {
        String phone = "+595981700013";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(1, 14),
                AppointmentStatus.CONFIRMED));

        ConversationResponse menu = say(phone, "menú");
        assertThat(menu.getReply()).contains("1. 📅 Reservar un turno");
        assertThat(statesByKey.get(key(1L, phone)).isMenuPending()).isTrue();

        assertThat(say(phone, "2").getReply()).contains("¿Querés cancelarla?");
        verify(aiProvider, never()).generateResponse(anyString(), anyString());
    }

    @Test
    void menuNumbersAreIgnoredAfterResetAndAfterStateExpiry() {
        String phone = "+595981700014";
        greet(phone);
        say(phone, "/reset");
        assertThat(statesByKey.get(key(1L, phone)).isMenuPending()).isFalse();
        stubAi("1", "INTENT: UNKNOWN\nCONFIDENCE: 0.3\nREPLY: ¿Me contás más?");
        assertThat(say(phone, "1").getReply()).contains("¿Me contás más?");

        String other = "+595981700015";
        greet(other);
        backdateState(1L, other, Duration.ofMinutes(45));
        assertThat(say(other, "1").getReply()).contains("¿Me contás más?");
        assertThat(statesByKey.get(key(1L, other)).isMenuPending()).isFalse();
    }

    @Test
    void menuStateIsIsolatedBetweenBusinessesAndUsesEachBusinessName() {
        String phone = "+595981700016";
        Business other = new Business();
        other.setId(2L);
        other.setName("Otra Barbería");
        other.setTimezone("America/Asuncion");
        lenient().when(businessRepository.findByIdAndActiveTrue(2L)).thenReturn(Optional.of(other));
        stubCatalog(2L);
        greet(phone);

        // El menú pendiente es del negocio 1: en el negocio 2 el "1" no es una opción de menú.
        stubAi("1", "INTENT: UNKNOWN\nCONFIDENCE: 0.3\nREPLY: ¿Me contás más?");
        assertThat(conversationService.processChannelConversation(2L, phone, "1").getReply())
                .contains("¿Me contás más?");
        assertThat(statesByKey.get(key(1L, phone)).isMenuPending()).isTrue();

        ConversationResponse welcome = conversationService.processChannelConversation(2L, "+595981700099", "Hola");
        assertThat(welcome.getReply()).contains("Otra Barbería").doesNotContain("Peluquería Elegance");
    }

    // ---------------------------------------------------------------------------------------
    // GS-BOT-006: fecha conservada tras un rechazo por disponibilidad y horas sueltas ("19hs")
    // ---------------------------------------------------------------------------------------

    // ---------------------------------------------------------------------------------------
    // Respuestas condicionales ante una propuesta y etapa del nombre
    // ---------------------------------------------------------------------------------------

    /** Propuesta pendiente: "Corte" mañana a las 14 con Juan. */
    private ConversationState proposeCorteTomorrowAt14(String phone) {
        startCorteTomorrow(phone, employee(3L, "Juan", "Gómez", corteService()));
        assertThat(say(phone, "14").getReply()).contains("¿Confirmás?");
        return statesByKey.get(key(1L, phone));
    }

    /** Igual que la anterior, para un teléfono sin Customer que ya respondió "sí". */
    private ConversationState reachNameStage(String phone) {
        ConversationState state = proposeCorteTomorrowAt14(phone);
        customersByPhone.remove(phone);
        state.setCustomerId(null);
        assertThat(say(phone, "sí").getReply()).contains("¿Cuál es tu nombre?");
        return state;
    }

    private static String aiNewTime(String startAt) {
        return "INTENT: BOOK_APPOINTMENT\nSTART_AT: " + startAt + "\nCONFIDENCE: 0.9\nREPLY: no importa";
    }

    private static final String AI_NOTHING_NEW = "INTENT: UNKNOWN\nCONFIDENCE: 0.3\nREPLY: Listo, reservado";

    @Test
    void yesWithAChangeProposesTheNewTimeInsteadOfBookingTheOldOne() {
        String phone = "+595981920001";
        ConversationState state = proposeCorteTomorrowAt14(phone);
        lenientAi("sí, pero a las 17", aiNewTime("a las 17"));

        ConversationResponse reply = say(phone, "sí, pero a las 17");

        assertThat(reply.getReply()).contains("17:00").contains("¿Confirmás?");
        assertThat(state.getPendingStartAt()).isEqualTo(tomorrowAt(17));
        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void noWithAChangeKeepsTheDraftAndProposesTheNewTime() {
        String phone = "+595981920002";
        ConversationState state = proposeCorteTomorrowAt14(phone);
        lenientAi("no, mejor a las 17", aiNewTime("a las 17"));

        say(phone, "no, mejor a las 17");

        assertThat(state.getPendingServiceId()).isEqualTo(4L);
        assertThat(state.getPendingStartAt()).isEqualTo(tomorrowAt(17));
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_CONFIRMATION);
        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void anUnclearReplyRepeatsTheProposalInsteadOfUsingTheAiText() {
        String phone = "+595981920003";
        ConversationState state = proposeCorteTomorrowAt14(phone);
        lenientAi("mmm a ver", AI_NOTHING_NEW);

        ConversationResponse reply = say(phone, "mmm a ver");

        assertThat(reply.getReply()).startsWith("Todavía no reservé nada.").contains("¿Confirmás?")
                .doesNotContain("Listo, reservado");
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_CONFIRMATION);
        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void anAmbiguousNewTimeDiscardsTheProposedOne() {
        String phone = "+595981920004";
        ConversationState state = proposeCorteTomorrowAt14(phone);

        assertThat(say(phone, "5").getReply()).contains("¿Te referís a las 05:00 o a las 17:00?");

        assertThat(state.getPendingStartAt()).isNull();
        assertThat(state.getPendingDate()).isEqualTo(tomorrow());
        assertThat(state.getStage()).isEqualTo(ConversationStage.COLLECTING);
        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void anAmbiguousNewTimeExtractedByTheAiAlsoDiscardsTheProposedOne() {
        String phone = "+595981920005";
        ConversationState state = proposeCorteTomorrowAt14(phone);
        lenientAi("mejor a las 5", aiNewTime("a las 5"));

        say(phone, "mejor a las 5");

        assertThat(state.getPendingStartAt()).isNull();
        assertThat(state.getStage()).isEqualTo(ConversationStage.COLLECTING);
        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void refusingAtTheNameStageCancelsWithoutCreatingCustomerOrAppointment() {
        String phone = "+595981920006";
        ConversationState state = reachNameStage(phone);

        ConversationResponse reply = say(phone, "mejor no");

        assertThat(reply.getReply()).contains("cancelé la propuesta");
        assertThat(state.getPendingServiceId()).isNull();
        assertThat(customersByPhone).doesNotContainKey(phone);
        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void aQuestionAtTheNameStageAsksForTheNameAgain() {
        String phone = "+595981920007";
        ConversationState state = reachNameStage(phone);
        lenientAi("¿cuánto sale?", AI_NOTHING_NEW);

        ConversationResponse reply = say(phone, "¿cuánto sale?");

        assertThat(reply.getReply()).contains("¿Me decís tu nombre?");
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_CUSTOMER_NAME);
        assertThat(customersByPhone).doesNotContainKey(phone);
        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void aChangeAtTheNameStageProposesItAgainWithoutCreatingAnything() {
        String phone = "+595981920008";
        ConversationState state = reachNameStage(phone);
        lenientAi("mejor a las 17", aiNewTime("a las 17"));

        ConversationResponse reply = say(phone, "mejor a las 17");

        assertThat(reply.getReply()).contains("17:00").contains("¿Confirmás?");
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_CONFIRMATION);
        assertThat(customersByPhone).doesNotContainKey(phone);
        verify(appointmentService, never()).create(any(), any());
    }

    // ---------------------------------------------------------------------------------------
    // Ejemplos de respuesta: lo que el bot sugiere escribir tiene que funcionar
    // ---------------------------------------------------------------------------------------

    @Test
    void theChangeSuggestedInTheProposalIsUnderstood() {
        String phone = "+595981930001";
        ConversationState state = proposeCorteTomorrowAt14(phone);
        lenientAi("mejor a las 15:00", aiNewTime("a las 15:00"));

        ConversationResponse reply = say(phone, "mejor a las 15:00");

        assertThat(state.getPendingStartAt()).isEqualTo(tomorrowAt(15));
        assertThat(reply.getReply()).contains("Por ejemplo: \"sí\" para reservar")
                .contains("\"mejor a las 16:00\"");
    }

    @Test
    void theHourSuggestedAfterRejectingTheTimeIsUnderstood() {
        String phone = "+595981930002";
        ConversationState state = proposeCorteTomorrowAt14(phone);

        assertThat(say(phone, "otra hora").getReply()).endsWith("Por ejemplo: \"15:00\"");
        say(phone, "15:00");

        assertThat(state.getPendingStartAt()).isEqualTo(tomorrowAt(15));
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_CONFIRMATION);
    }

    @Test
    void theNameSuggestedWhenAskingForItIsAccepted() {
        assertThat(new CustomerIdentityResolver(customerRepository).extractName("Ana Gómez")).isPresent();
    }

    // ---------------------------------------------------------------------------------------
    // La fecha se conserva cuando falta aclarar la hora
    // ---------------------------------------------------------------------------------------

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"mañana a las 4", "mañana a las 25"})
    void answeringOnlyTheHourAfterAClarificationKeepsTheRequestedDate(String startAt) {
        String phone = "+595981940001";
        existingCustomer(phone, "Cristian");
        Employee juan = employee(3L, "Juan", "Gómez", corteService());
        stubServiceLookup("Corte", corteService());
        stubEmployeeListing(juan);
        lenientAi("Quiero un corte", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nSTART_AT: " + startAt
                + "\nCONFIDENCE: 0.9\nREPLY: no importa");

        say(phone, "Quiero un corte");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingDate()).isEqualTo(tomorrow());

        say(phone, "16:00");

        assertThat(state.getPendingStartAt()).isEqualTo(tomorrowAt(16));
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_CONFIRMATION);
    }

    @Test
    void anAmbiguousChangeWithANewDateKeepsThatDateInsteadOfTheProposedOne() {
        String phone = "+595981940002";
        ConversationState state = proposeCorteTomorrowAt14(phone);
        lenientAi("mejor pasado mañana a las 4", aiNewTime("pasado mañana a las 4"));

        say(phone, "mejor pasado mañana a las 4");

        assertThat(state.getPendingDate()).isEqualTo(tomorrow().plusDays(1));
        assertThat(state.getPendingStartAt()).isNull();
        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void anUnclearNewHourWhileConfirmingARescheduleNeverExecutesTheOldProposal() {
        String phone = "+595981940003";
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(2, 14),
                AppointmentStatus.CONFIRMED));
        when(appointmentService.checkRescheduleForCustomer(eq(1L), eq(customer.getId()), eq(50L), any(Instant.class)))
                .thenReturn(AvailabilityCheck.AVAILABLE);
        lenientAi("cambiar a mañana a las 15",
                "INTENT: RESCHEDULE_APPOINTMENT\nSTART_AT: mañana a las 15\nCONFIDENCE: 0.9\nREPLY: no importa");
        lenientAi("mejor a las 5", aiNewTime("a las 5"));
        lenientAi("17:00", aiNewTime("a las 17:00"));
        say(phone, "cambiar a mañana a las 15");
        ConversationState state = statesByKey.get(key(1L, phone));

        say(phone, "mejor a las 5");

        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_RESCHEDULE_TIME);
        assertThat(state.getPendingOperationNewStartAt()).isNull();
        assertThat(state.getPendingOperationNewDate()).isEqualTo(tomorrow());

        say(phone, "17:00");

        assertThat(state.getPendingOperationNewStartAt()).isEqualTo(tomorrowAt(17));
        verify(appointmentService, never()).rescheduleForCustomer(anyLong(), anyLong(), anyLong(), any());
    }

    // ---------------------------------------------------------------------------------------
    // Reprogramar cambiando solo la hora (o solo el día)
    // ---------------------------------------------------------------------------------------

    /** Menú "3" con una única cita dentro de dos días a las 10:00. */
    private ConversationState startRescheduleOfAppointmentInTwoDays(String phone) {
        Customer customer = existingCustomer(phone, "Cristian");
        stubOwnAppointments(customer, apptResponse(50L, customer.getId(), "Corte Premium", daysAhead(2, 10),
                AppointmentStatus.CONFIRMED));
        lenient().when(appointmentService.checkRescheduleForCustomer(eq(1L), eq(customer.getId()), eq(50L),
                any(Instant.class))).thenReturn(AvailabilityCheck.AVAILABLE);
        greet(phone);
        say(phone, "3");
        return statesByKey.get(key(1L, phone));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "Para ese mismo día a las 15 horas", "Para ese mismo día a las 15", "El mismo día a las 15",
            "ese día a las 15hs, por favor", "a las 15 del mismo día", "a las 15", "15:00", "15"})
    void changingOnlyTheTimeKeepsTheDayOfTheAppointment(String message) {
        String phone = "+595981950001";
        ConversationState state = startRescheduleOfAppointmentInTwoDays(phone);

        ConversationResponse reply = say(phone, message);

        assertThat(reply.getReply()).contains("¿Querés pasarla a").contains("15:00");
        assertThat(state.getPendingOperationNewStartAt()).isEqualTo(daysAhead(2, 15));
        verify(appointmentService, never()).rescheduleForCustomer(anyLong(), anyLong(), anyLong(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"15", "a las 15", "ese mismo día a las 15"})
    void aTimeWithoutDateExtractedByTheAiAlsoKeepsTheDayOfTheAppointment(String extracted) {
        String phone = "+595981950002";
        ConversationState state = startRescheduleOfAppointmentInTwoDays(phone);
        lenientAi("podría ser tipo tres de la siesta", aiNewTime(extracted));

        say(phone, "podría ser tipo tres de la siesta");

        assertThat(state.getPendingOperationNewStartAt()).isEqualTo(daysAhead(2, 15));
    }

    @Test
    void sayingOnlyTheSameDayAsksForTheHour() {
        String phone = "+595981950003";
        ConversationState state = startRescheduleOfAppointmentInTwoDays(phone);

        assertThat(say(phone, "para ese mismo día").getReply()).contains("¿A qué hora");
        say(phone, "15:00");

        assertThat(state.getPendingOperationNewStartAt()).isEqualTo(daysAhead(2, 15));
    }

    @Test
    void anotherDayAtTheSameTimeKeepsTheHourOfTheAppointment() {
        String phone = "+595981950004";
        ConversationState state = startRescheduleOfAppointmentInTwoDays(phone);
        lenientAi("mañana a la misma hora", aiNewTime("mañana"));

        say(phone, "mañana a la misma hora");

        assertThat(state.getPendingOperationNewStartAt()).isEqualTo(tomorrowAt(10));
    }

    @Test
    void afterAnUnavailableHourAnotherHourStaysOnTheRequestedDay() {
        String phone = "+595981950005";
        ConversationState state = startRescheduleOfAppointmentInTwoDays(phone);
        Long customerId = state.getCustomerId();
        when(appointmentService.checkRescheduleForCustomer(1L, customerId, 50L, tomorrowAt(20)))
                .thenReturn(AvailabilityCheck.unavailable(AvailabilityReason.OUTSIDE_SCHEDULE));
        lenientAi("mañana a las 20", aiNewTime("mañana a las 20"));

        say(phone, "mañana a las 20");
        say(phone, "15");

        assertThat(state.getPendingOperationNewStartAt()).isEqualTo(tomorrowAt(15));
    }

    // ---------------------------------------------------------------------------------------
    // El cliente indica solo el día: nunca se asume una hora
    // ---------------------------------------------------------------------------------------

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "Para mañana                   | mañana a las 08:00",
            "mañana                        | mañana a las 15",
            "mañana                        | a las 8",
            "me gustaría ir mañana         | mañana a las 08:00",
            "mañana por la tarde si se puede | mañana de la tarde a las 3"})
    void anHourTheCustomerNeverSaidIsIgnoredAndAsked(String message, String aiStartAt) {
        String phone = "+595981960001";
        existingCustomer(phone, "Cristian");
        Service corte = corteService();
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(employee(3L, "Juan", "Gómez", corte));
        lenientAi("Quiero un corte", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nCONFIDENCE: 0.9\nREPLY: no");
        lenientAi(message, aiNewTime(aiStartAt));
        say(phone, "Quiero un corte");

        ConversationResponse reply = say(phone, message);

        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(reply.getReply()).contains("¿A qué hora");
        assertThat(state.getPendingDate()).isEqualTo(tomorrow());
        assertThat(state.getPendingStartAt()).isNull();

        say(phone, "15:00");

        assertThat(state.getPendingStartAt()).isEqualTo(tomorrowAt(15));
        assertThat(state.getStage()).isEqualTo(ConversationStage.AWAITING_CONFIRMATION);
    }

    @Test
    void reschedulingToADayWithoutHourAsksForItInsteadOfAcceptingTheAiHour() {
        String phone = "+595981960002";
        ConversationState state = startRescheduleOfAppointmentInTwoDays(phone);
        lenientAi("Para mañana", aiNewTime("mañana a las 08:00"));

        assertThat(say(phone, "Para mañana").getReply()).contains("¿A qué hora");

        assertThat(state.getPendingOperationNewDate()).isEqualTo(tomorrow());
        assertThat(state.getPendingOperationNewStartAt()).isNull();
    }

    // ---------------------------------------------------------------------------------------
    // Fallo al guardar el estado
    // ---------------------------------------------------------------------------------------

    @Test
    void aConfirmedBookingIsStillAnsweredIfSavingTheStateFails() {
        String phone = "+595981970001";
        proposeCorteTomorrowAt14(phone);
        AppointmentResponse created = new AppointmentResponse();
        created.setId(990L);
        created.setServiceName("Corte");
        created.setEmployeeName("Juan Gómez");
        created.setCustomerName("Cristian");
        created.setStartAt(tomorrowAt(14));
        when(appointmentService.create(eq(1L), any())).thenReturn(created);
        when(conversationStateRepository.save(any())).thenThrow(new IllegalStateException("db down"));

        ConversationResponse reply = say(phone, "sí");

        assertThat(reply.getAppointmentId()).isEqualTo(990L);
        assertThat(reply.getReply()).contains("quedó confirmado");
    }

    @Test
    void aFailureToSaveTheStateWithoutAnyAppointmentIsPropagated() {
        String phone = "+595981970002";
        proposeCorteTomorrowAt14(phone);
        when(conversationStateRepository.save(any())).thenThrow(new IllegalStateException("db down"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> say(phone, "no"))
                .isInstanceOf(IllegalStateException.class);
    }

    // ---------------------------------------------------------------------------------------
    // Nombres parecidos de profesionales y servicios
    // ---------------------------------------------------------------------------------------

    private static String aiEmployee(String name) {
        return "INTENT: BOOK_APPOINTMENT\nEMPLOYEE_NAME: " + name + "\nCONFIDENCE: 0.9\nREPLY: no importa";
    }

    @Test
    void twoProfessionalsWithTheSameFirstNameMakeTheBotAskWhichOne() {
        String phone = "+595981980001";
        Employee perez = employee(3L, "Juan", "Pérez", corteService());
        Employee gomez = employee(5L, "Juan", "Gómez", corteService());
        startCorteTomorrow(phone, perez, gomez);
        lenientAi("a las 15 con Juan", "INTENT: BOOK_APPOINTMENT\nEMPLOYEE_NAME: Juan\n"
                + "START_AT: mañana a las 15\nCONFIDENCE: 0.9\nREPLY: no importa");
        lenientAi("con Juan Gomez", aiEmployee("Juan Gomez"));

        ConversationResponse question = say(phone, "a las 15 con Juan");

        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(question.getReply()).contains("Juan Pérez y Juan Gómez").contains("¿Con cuál preferís?")
                .contains("Por ejemplo: \"con Juan Pérez\"");
        assertThat(state.getPendingEmployeeId()).isNull();
        assertThat(state.getPendingStartAt()).isEqualTo(tomorrowAt(15));

        ConversationResponse proposal = say(phone, "con Juan Gomez");

        assertThat(state.getPendingEmployeeId()).isEqualTo(5L);
        assertThat(proposal.getReply()).contains("Juan Gómez").contains("15:00").contains("¿Confirmás?");
    }

    @Test
    void aSimilarNameIsNeverAssignedToAnotherProfessional() {
        String phone = "+595981980002";
        startCorteTomorrow(phone, employee(3L, "Juan", "Gómez", corteService()));
        lenientAi("con Juana", aiEmployee("Juana"));

        assertThat(say(phone, "con Juana").getReply()).contains("No encontré a ese profesional");
        assertThat(statesByKey.get(key(1L, phone)).getPendingEmployeeId()).isNull();
    }

    @Test
    void aPartialServiceNameMatchingSeveralShowsThemToChooseByNumber() {
        String phone = "+595981980003";
        existingCustomer(phone, "Cristian");
        Service barba = service(7L, "Corte + Barba", new BigDecimal("45000"));
        Service premium = service(8L, "Corte Premium", new BigDecimal("80000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                eq(1L), eq("cort"), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(premium, barba)));
        when(serviceRepository.findByIdAndBusinessIdAndActiveTrue(8L, 1L)).thenReturn(Optional.of(premium));
        lenientAi("quiero un cort", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: cort\nCONFIDENCE: 0.9\nREPLY: no");

        ConversationResponse question = say(phone, "quiero un cort");

        assertThat(question.getReply()).contains("Hay varios servicios que coinciden")
                .contains("1. Corte + Barba").contains("2. Corte Premium");
        say(phone, "2");
        assertThat(statesByKey.get(key(1L, phone)).getPendingServiceId()).isEqualTo(8L);
    }

    @Test
    void theExactServiceNameWinsOverLongerOnes() {
        String phone = "+595981980004";
        existingCustomer(phone, "Cristian");
        Service corte = corteService();
        Service barba = service(7L, "Corte + Barba", new BigDecimal("45000"));
        when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                eq(1L), eq("corte"), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(barba, corte)));
        lenient().when(serviceRepository.findByIdAndBusinessIdAndActiveTrue(4L, 1L)).thenReturn(Optional.of(corte));
        lenientAi("un corte porfa", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: corte\nCONFIDENCE: 0.9\nREPLY: no");

        say(phone, "un corte porfa");

        assertThat(statesByKey.get(key(1L, phone)).getPendingServiceId()).isEqualTo(4L);
    }

    // ---------------------------------------------------------------------------------------
    // Alquiler de espacios: el espacio libre se asigna solo
    // ---------------------------------------------------------------------------------------

    private static final String VOLEY_TOMORROW_AT_15 = "vóley mañana a las 15";

    /** Negocio de alquiler con canchas de vóley (sin apellido); la Cancha A tiene id mayor a propósito. */
    private Service startVoleyRental(String phone) {
        business.setBusinessType(com.victor.appointmentmanager.api.shared.enums.BusinessType.SPACE_RENTAL);
        existingCustomer(phone, "Cristian");
        Service voley = service(9L, "Vóley", new BigDecimal("120000"));
        voley.setDurationMinutes(60);
        stubServiceLookup("Vóley", voley);
        stubEmployeeListing(employee(7L, "Cancha A", null, voley), employee(6L, "Cancha B", null, voley));
        lenientAi(VOLEY_TOMORROW_AT_15, "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Vóley\n"
                + "START_AT: mañana a las 15\nHOURS: 1\nCONFIDENCE: 0.9\nREPLY: no importa");
        // Por defecto todo el tramo está libre; cada test simula lo ocupado.
        lenient().when(appointmentService.isAvailable(anyLong(), anyLong(), nullable(Long.class), any(Instant.class),
                anyInt())).thenReturn(true);
        return voley;
    }

    @Test
    void spaceRentalAssignsTheFirstFreeSpaceWithoutAskingWhichOne() {
        String phone = "+595981990001";
        startVoleyRental(phone);

        ConversationResponse reply = say(phone, VOLEY_TOMORROW_AT_15);

        assertThat(reply.getReply())
                .contains("Tenemos lugar para Vóley mañana de 15:00 a 16:00 en Cancha A (1 hora) por Gs. 120.000")
                .contains("¿Confirmás?").doesNotContain("¿Con cuál").doesNotContain("null");
        assertThat(statesByKey.get(key(1L, phone)).getPendingEmployeeId()).isEqualTo(7L);
    }

    // --- Cantidad de horas ---------------------------------------------------------------------

    private static final String VOLEY_NO_HOURS = "quiero vóley mañana a las 15";

    private ConversationState askedForHours(String phone) {
        startVoleyRental(phone);
        lenientAi(VOLEY_NO_HOURS, "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Vóley\n"
                + "START_AT: mañana a las 15\nCONFIDENCE: 0.9\nREPLY: no importa");
        assertThat(say(phone, VOLEY_NO_HOURS).getReply()).contains("¿Por cuántas horas?")
                .contains("Cada hora cuesta Gs. 120.000").doesNotContain("¿Confirmás?");
        return statesByKey.get(key(1L, phone));
    }

    @Test
    void theCustomerChoosesHowManyHoursAndPaysForAllOfThem() {
        String phone = "+595981991001";
        ConversationState state = askedForHours(phone);

        ConversationResponse proposal = say(phone, "3");

        assertThat(proposal.getReply())
                .contains("Tenemos lugar para Vóley mañana de 15:00 a 18:00 en Cancha A (3 horas) por Gs. 360.000");
        assertThat(state.getPendingUnits()).isEqualTo(3);
        verify(appointmentService).isAvailable(1L, 7L, 9L, tomorrowAt(15), 3);

        AppointmentResponse created = new AppointmentResponse();
        created.setId(777L);
        created.setStartAt(tomorrowAt(15));
        created.setEndAt(tomorrowAt(18));
        created.setServiceName("Vóley");
        created.setEmployeeName("Cancha A");
        created.setCustomerName("Cristian");
        created.setTotalPrice(new BigDecimal("360000"));
        org.mockito.ArgumentCaptor<CreateAppointmentRequest> request =
                org.mockito.ArgumentCaptor.forClass(CreateAppointmentRequest.class);
        when(appointmentService.create(eq(1L), request.capture())).thenReturn(created);

        ConversationResponse booked = say(phone, "sí");

        assertThat(request.getValue().getUnits()).isEqualTo(3);
        assertThat(booked.getReply()).contains("mañana de 15:00 a 18:00").contains("Total: Gs. 360.000");
    }

    @Test
    void hoursCanBeChangedBeforeConfirming() {
        String phone = "+595981991002";
        askedForHours(phone);
        say(phone, "3 horas");

        ConversationResponse changed = say(phone, "mejor 2 horas");

        assertThat(changed.getReply()).contains("de 15:00 a 17:00").contains("(2 horas)").contains("Gs. 240.000");
    }

    @Test
    void tooManyHoursAreRejectedWithoutLosingTheDraft() {
        String phone = "+595981991003";
        ConversationState state = askedForHours(phone);

        assertThat(say(phone, "10").getReply()).contains("entre 1 y 6 horas");
        assertThat(state.getPendingUnits()).isNull();
        assertThat(state.getPendingStartAt()).isEqualTo(tomorrowAt(15));
    }

    @Test
    void theWholeRangeMustBeFree() {
        String phone = "+595981991004";
        ConversationState state = askedForHours(phone);
        when(appointmentService.isAvailable(eq(1L), anyLong(), nullable(Long.class), eq(tomorrowAt(15)), eq(3)))
                .thenReturn(false);

        assertThat(say(phone, "3").getReply())
                .contains("No hay ningún lugar libre mañana de 15:00 a 18:00").contains("menos horas");
        assertThat(state.getPendingUnits()).isEqualTo(3);
        assertThat(state.getPendingDate()).isEqualTo(tomorrow());
    }

    @Test
    void aRangeExtractedByTheAiSetsTheHoursWithoutAsking() {
        String phone = "+595981991005";
        startVoleyRental(phone);
        lenientAi("vóley mañana de 15 a 18", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Vóley\n"
                + "START_AT: mañana a las 15\nHOURS: 3\nCONFIDENCE: 0.9\nREPLY: no importa");

        assertThat(say(phone, "vóley mañana de 15 a 18").getReply()).contains("de 15:00 a 18:00").contains("(3 horas)");
    }

    @Test
    void aBusinessWithAppointmentsNeverAsksForHours() {
        String phone = "+595981991006";
        startCorteTomorrow(phone, employee(3L, "Juan", "Gómez", corteService()));

        assertThat(say(phone, "15").getReply()).contains("¿Confirmás?").doesNotContain("cuántas horas");
    }

    @Test
    void spaceRentalSkipsATakenSpace() {
        String phone = "+595981990002";
        startVoleyRental(phone);
        when(appointmentService.isAvailable(eq(1L), eq(7L), nullable(Long.class), eq(tomorrowAt(15))))
                .thenReturn(false);

        assertThat(say(phone, VOLEY_TOMORROW_AT_15).getReply()).contains("en Cancha B");
        assertThat(statesByKey.get(key(1L, phone)).getPendingEmployeeId()).isEqualTo(6L);
    }

    @Test
    void aRequestedSpaceThatIsTakenFallsBackToAnotherFreeOne() {
        String phone = "+595981990003";
        startVoleyRental(phone);
        when(appointmentService.isAvailable(eq(1L), eq(7L), nullable(Long.class), eq(tomorrowAt(15))))
                .thenReturn(false);
        lenientAi("la cancha A mañana a las 15", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Vóley\n"
                + "EMPLOYEE_NAME: Cancha A\nSTART_AT: mañana a las 15\nHOURS: 1\nCONFIDENCE: 0.9\nREPLY: no importa");

        assertThat(say(phone, "la cancha A mañana a las 15").getReply()).contains("en Cancha B").contains("¿Confirmás?");
    }

    @Test
    void noFreeSpaceAtThatTimeSaysSoAndKeepsTheDate() {
        String phone = "+595981990004";
        startVoleyRental(phone);
        when(appointmentService.isAvailable(eq(1L), anyLong(), nullable(Long.class), eq(tomorrowAt(15))))
                .thenReturn(false);

        assertThat(say(phone, VOLEY_TOMORROW_AT_15).getReply()).contains("No hay disponibilidad mañana a las 15:00");
        assertThat(statesByKey.get(key(1L, phone)).getPendingDate()).isEqualTo(tomorrow());
    }

    @Test
    void spaceRentalListsEachTimeWithAnyFreeSpaceWithoutNamingThem() {
        String phone = "+595981990005";
        startVoleyRental(phone);
        when(appointmentService.findAvailableSlots(eq(1L), eq(7L), eq(9L), eq(tomorrow()), anyInt()))
                .thenReturn(List.of(tomorrowAt(15), tomorrowAt(16)));
        when(appointmentService.findAvailableSlots(eq(1L), eq(6L), eq(9L), eq(tomorrow()), anyInt()))
                .thenReturn(List.of(tomorrowAt(16), tomorrowAt(17)));
        lenientAi("¿qué horarios hay mañana para vóley?", "INTENT: CHECK_AVAILABILITY\nSERVICE_NAME: Vóley\n"
                + "START_AT: mañana\nCONFIDENCE: 0.9\nREPLY: no importa");

        String reply = say(phone, "¿qué horarios hay mañana para vóley?").getReply();

        assertThat(reply).contains("• Por la tarde: 15:00, 16:00, 17:00").doesNotContain("Cancha A").doesNotContain("¿Con quién");
    }

    @Test
    void appointmentBusinessesStillAskWhichProfessional() {
        String phone = "+595981990006";
        startCorteTomorrow(phone, employee(3L, "Juan", "Gómez", corteService()), employee(5L, "Ana", "Paz", corteService()));

        assertThat(say(phone, "15").getReply()).contains("¿Con cuál prefieres reservar?");
    }

    private LocalDate tomorrow() {
        return LocalDate.now(ASUNCION).plusDays(1);
    }

    private Instant tomorrowAt(int hour) {
        return tomorrow().atTime(hour, 0).atZone(ASUNCION).toInstant();
    }

    private void lenientAi(String userMessage, String rawResponse) {
        lenient().when(aiProvider.generateResponse(anyString(), eq(userMessage))).thenReturn(rawResponse);
    }

    private static final String AI_CORTE_TOMORROW = "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\n"
            + "START_AT: mañana\nCONFIDENCE: 0.9\nREPLY: no importa";

    private Service corteService() {
        return service(4L, "Corte", new BigDecimal("65000"));
    }

    /** Cliente existente, servicio "Corte" y "Quiero un corte mañana": queda con fecha y sin hora. */
    private void startCorteTomorrow(String phone, Employee... employees) {
        existingCustomer(phone, "Cristian");
        Service corte = employees[0].getServices().iterator().next();
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(employees);
        lenientAi("Quiero un corte mañana", AI_CORTE_TOMORROW);
        ConversationResponse reply = say(phone, "Quiero un corte mañana");
        assertThat(reply.getReply()).contains("¿A qué hora");
    }

    private void unavailableAt(Instant startAt, Employee... employees) {
        for (Employee employee : employees) {
            lenient().when(appointmentService.isAvailable(eq(1L), eq(employee.getId()), nullable(Long.class),
                    eq(startAt))).thenReturn(false);
            lenient().when(appointmentService.checkAvailability(eq(1L), eq(employee.getId()), nullable(Long.class),
                    eq(startAt))).thenReturn(AvailabilityCheck.unavailable(AvailabilityReason.OVERLAPPING));
        }
    }

    @Test
    void keepsTheDateWhenTheHourIsUnavailableAndAcceptsJustAnotherHour() {
        String phone = "+595981900001";
        Employee juan = employee(3L, "Juan", "Gómez", corteService());
        startCorteTomorrow(phone, juan);
        unavailableAt(tomorrowAt(18), juan);

        ConversationResponse rejected = say(phone, "18hs");

        assertThat(rejected.getReply()).contains("No hay disponibilidad mañana a las 18:00")
                .contains("¿Querés probar otro horario?");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingDate()).isEqualTo(tomorrow());
        assertThat(state.getPendingStartAt()).isNull();
        assertThat(state.hasPendingService()).isTrue();

        ConversationResponse retry = say(phone, "19hs");

        assertThat(retry.getReply()).contains("¿Confirmás?").contains("19:00").doesNotContain("¿Para cuándo");
        verify(appointmentService).isAvailable(eq(1L), eq(3L), nullable(Long.class), eq(tomorrowAt(19)));
        assertThat(state.getPendingStartAt()).isEqualTo(tomorrowAt(19));
        verify(aiProvider, never()).generateResponse(anyString(), eq("18hs"));
        verify(aiProvider, never()).generateResponse(anyString(), eq("19hs"));
        verify(appointmentService, never()).create(any(), any());
    }

    @Test
    void keepsTheDateWhenTheSelectedEmployeeIsBusy() {
        String phone = "+595981900002";
        Employee juan = employee(3L, "Juan", "Gómez", corteService());
        existingCustomer(phone, "Cristian");
        stubServiceLookup("Corte", juan.getServices().iterator().next());
        stubEmployeeListing(juan);
        lenientAi("Quiero un corte mañana con Juan", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\n"
                + "EMPLOYEE_NAME: Juan\nSTART_AT: mañana\nCONFIDENCE: 0.9\nREPLY: no importa");
        say(phone, "Quiero un corte mañana con Juan");
        unavailableAt(tomorrowAt(18), juan);

        ConversationResponse rejected = say(phone, "18 hs");

        assertThat(rejected.getReply()).contains("no está disponible mañana a las 18:00");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingDate()).isEqualTo(tomorrow());
        assertThat(state.getPendingEmployeeId()).isEqualTo(3L);

        assertThat(say(phone, "19h").getReply()).contains("¿Confirmás?").contains("19:00");
    }

    @Test
    void keepsTheDateWhenNoEmployeeIsAvailableAtThatHour() {
        String phone = "+595981900003";
        Service corte = corteService();
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        Employee ana = employee(7L, "Ana", "Paz", corte);
        startCorteTomorrow(phone, juan, ana);
        unavailableAt(tomorrowAt(18), juan, ana);

        assertThat(say(phone, "18:00").getReply()).contains("No hay disponibilidad mañana a las 18:00");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingDate()).isEqualTo(tomorrow());
        assertThat(state.getPendingStartAt()).isNull();

        ConversationResponse retry = say(phone, "19");
        assertThat(retry.getReply()).contains("19:00").doesNotContain("¿Para cuándo");
        verify(appointmentService).isAvailable(eq(1L), eq(3L), nullable(Long.class), eq(tomorrowAt(19)));
        verify(appointmentService).isAvailable(eq(1L), eq(7L), nullable(Long.class), eq(tomorrowAt(19)));
    }

    @Test
    void recognizesABareHourEvenIfTheAiWouldAnswerNone() {
        String phone = "+595981900004";
        Employee juan = employee(3L, "Juan", "Gómez", corteService());
        startCorteTomorrow(phone, juan);
        lenientAi("19hs", "INTENT: UNKNOWN\nSTART_AT: NONE\nCONFIDENCE: 0.2\nREPLY: ¿Podés repetir?");

        ConversationResponse reply = say(phone, "19hs");

        assertThat(reply.getReply()).contains("¿Confirmás?").contains("19:00");
        verify(aiProvider, never()).generateResponse(anyString(), eq("19hs"));
    }

    @Test
    void acceptsTheCommonHourFormatsAgainstTheKnownDate() {
        List<String> formats = List.of("18hs", "18 hs", "18h", "18", "18:00", "a las 18", "18 horas",
                "6 de la tarde");
        for (int i = 0; i < formats.size(); i++) {
            String phone = "+59598190011" + i;
            Employee juan = employee(3L, "Juan", "Gómez", corteService());
            startCorteTomorrow(phone, juan);

            ConversationResponse reply = say(phone, formats.get(i));

            assertThat(reply.getReply()).as(formats.get(i)).contains("¿Confirmás?").contains("18:00");
            assertThat(statesByKey.get(key(1L, phone)).getPendingStartAt()).as(formats.get(i))
                    .isEqualTo(tomorrowAt(18));
        }
    }

    @Test
    void asksAmPmForAmbiguousHoursAndRejectsInvalidOnesKeepingTheDate() {
        String phone = "+595981900005";
        Employee juan = employee(3L, "Juan", "Gómez", corteService());
        startCorteTomorrow(phone, juan);
        ConversationState state = statesByKey.get(key(1L, phone));

        assertThat(say(phone, "5").getReply()).contains("¿Te referís a las 05:00 o a las 17:00?");
        assertThat(state.getPendingDate()).isEqualTo(tomorrow());
        assertThat(state.getPendingStartAt()).isNull();

        for (String invalid : List.of("25", "18:75", "99hs")) {
            assertThat(say(phone, invalid).getReply()).as(invalid).contains("no es válida");
            assertThat(state.getPendingDate()).as(invalid).isEqualTo(tomorrow());
            assertThat(state.getPendingStartAt()).as(invalid).isNull();
        }
    }

    @Test
    void doesNotTreatAnHourAsATimeWithoutADateInContext() {
        String phone = "+595981900006";
        existingCustomer(phone, "Cristian");
        lenientAi("18hs", "INTENT: UNKNOWN\nSTART_AT: NONE\nCONFIDENCE: 0.2\nREPLY: ¿En qué te ayudo?");

        say(phone, "18hs");

        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingStartAt()).isNull();
        assertThat(state.getPendingDate()).isNull();
    }

    @Test
    void catalogNumberIsAServiceChoiceNotAnHourEvenWithADateInContext() {
        String phone = "+595981900007";
        existingCustomer(phone, "Cristian");
        Service corte = corteService();
        Service color = service(5L, "Coloración", new BigDecimal("150000"));
        lenient().when(serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                eq(1L), eq(""), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(corte, color)));
        stubServiceLookup("Corte", corte);
        stubServiceLookup("Coloración", color);
        lenientAi("Quiero reservar mañana", "INTENT: BOOK_APPOINTMENT\nSTART_AT: mañana\nCONFIDENCE: 0.9\n"
                + "REPLY: no importa");
        say(phone, "Quiero reservar mañana");

        say(phone, "2");

        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingServiceId()).isIn(4L, 5L); // el orden del catálogo es detalle del formatter
        assertThat(state.getPendingStartAt()).isNull();
        assertThat(state.getPendingDate()).isEqualTo(tomorrow());
    }

    @Test
    void negativeTimeKeepsTheDateAndAsksForAnotherHour() {
        String phone = "+595981900008";
        Service corte = corteService();
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);

        ConversationResponse reply = say(phone, "No, mejor otro horario");

        assertThat(reply.getReply()).contains("otro horario");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingDate()).isEqualTo(tomorrow());
        assertThat(state.getPendingStartAt()).isNull();
        assertThat(state.hasPendingService()).isTrue();

        assertThat(say(phone, "17hs").getReply()).contains("¿Confirmás?").contains("17:00");
    }

    @Test
    void explicitDateChangeDoesNotKeepTheDate() {
        String phone = "+595981900009";
        Service corte = corteService();
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        proposeCorteBooking(phone, corte, juan);

        ConversationResponse reply = say(phone, "No, mejor otro día");

        assertThat(reply.getReply()).contains("¿Para qué día");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingDate()).isNull();
        assertThat(state.getPendingStartAt()).isNull();

        // Con la fecha conservada tras un rechazo, "otro día" también la descarta.
        String other = "+595981900010";
        Employee juan2 = employee(3L, "Juan", "Gómez", corteService());
        startCorteTomorrow(other, juan2);
        unavailableAt(tomorrowAt(18), juan2);
        say(other, "18hs");
        lenientAi("mejor otro día", "INTENT: BOOK_APPOINTMENT\nCONFIDENCE: 0.5\nREPLY: no importa");

        assertThat(say(other, "mejor otro día").getReply()).contains("¿Para cuándo");
        assertThat(statesByKey.get(key(1L, other)).getPendingDate()).isNull();
    }

    @Test
    void cancellingOrRestartingAfterARejectionClearsTheDraft() {
        String phone = "+595981900012";
        Employee juan = employee(3L, "Juan", "Gómez", corteService());
        startCorteTomorrow(phone, juan);
        unavailableAt(tomorrowAt(18), juan);
        say(phone, "18hs");
        ConversationState state = statesByKey.get(key(1L, phone));
        assertThat(state.getPendingDate()).isEqualTo(tomorrow());

        say(phone, "cancelar");

        assertThat(state.getPendingDate()).isNull();
        assertThat(state.hasPendingService()).isFalse();

        startCorteTomorrow(phone, juan);
        lenientAi("Quiero empezar de nuevo", "INTENT: BOOK_APPOINTMENT\nCONFIDENCE: 0.5\nREPLY: no importa");
        say(phone, "Quiero empezar de nuevo");
        assertThat(state.getPendingDate()).isNull();
        assertThat(state.hasPendingService()).isFalse();
    }

    @Test
    void confirmingAfterABareHourStillRevalidatesAvailability() {
        String phone = "+595981900013";
        Employee juan = employee(3L, "Juan", "Gómez", corteService());
        startCorteTomorrow(phone, juan);
        say(phone, "19hs");
        when(appointmentService.create(eq(1L), any())).thenThrow(new BusinessException("ocupado"));

        ConversationResponse reply = say(phone, "Sí");

        assertThat(reply.getReply()).contains("dejar de estar disponible");
        ArgumentCaptor<CreateAppointmentRequest> captor = ArgumentCaptor.forClass(CreateAppointmentRequest.class);
        verify(appointmentService).create(eq(1L), captor.capture());
        assertThat(captor.getValue().getStartAt()).isEqualTo(tomorrowAt(19));
    }

    // ---------------------------------------------------------------------------------------
    // GS-BOT-007: lista de horarios disponibles completa, o con aviso explícito cuando no lo es
    // ---------------------------------------------------------------------------------------

    private List<Instant> tomorrowSlots(LocalTime start, int count) {
        List<Instant> result = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            result.add(tomorrow().atTime(start.plusMinutes(30L * i)).atZone(ASUNCION).toInstant());
        }
        return result;
    }

    @Test
    void singleDayAvailabilityAsksForTheWholeDayAndShowsEveryReturnedSlot() {
        String phone = "+595981910001";
        Employee juan = employee(3L, "Juan", "Gómez", corteService());
        startCorteTomorrow(phone, juan);
        // Juan trabaja hasta las 12:00: 8 arranques de 30 min (08:00 .. 11:30).
        when(appointmentService.findAvailableSlots(eq(1L), eq(3L), eq(4L), eq(tomorrow()), eq(48)))
                .thenReturn(tomorrowSlots(LocalTime.of(8, 0), 8));
        lenientAi("¿Qué horarios tienen?", "INTENT: CHECK_AVAILABILITY\nCONFIDENCE: 0.8\nREPLY: no importa");

        String reply = say(phone, "¿Qué horarios tienen?").getReply();

        assertThat(reply).contains("• Por la mañana: 08:00, 08:30, 09:00, 09:30, 10:00, 10:30, 11:00, 11:30");
        assertThat(reply).doesNotContain("más").doesNotContain("Mañana: Mañana");
        assertThat(reply).contains("Mañana (").contains("verifico si está disponible.");
    }

    @Test
    void singleDayAvailabilityWithMoreThanEightMorningSlotsReportsTheRealRemainder() {
        String phone = "+595981910002";
        Employee juan = employee(3L, "Juan", "Gómez", corteService());
        startCorteTomorrow(phone, juan);
        when(appointmentService.findAvailableSlots(eq(1L), eq(3L), eq(4L), eq(tomorrow()), eq(48)))
                .thenReturn(tomorrowSlots(LocalTime.of(6, 0), 11)); // 06:00 .. 11:00
        lenientAi("¿Qué horarios tienen?", "INTENT: CHECK_AVAILABILITY\nCONFIDENCE: 0.8\nREPLY: no importa");

        String reply = say(phone, "¿Qué horarios tienen?").getReply();

        assertThat(reply).contains("09:30… y 3 horarios más");
        assertThat(reply).doesNotContain("al menos").doesNotContain("puede haber");
    }

    @Test
    void lookaheadListThatHitsTheInternalLimitDoesNotClaimToBeComplete() {
        String phone = "+595981910003";
        existingCustomer(phone, "Cristian");
        Service corte = corteService();
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        stubServiceLookup("Corte", corte);
        stubEmployeeListing(juan);
        lenientAi("Quiero un corte", "INTENT: BOOK_APPOINTMENT\nSERVICE_NAME: Corte\nCONFIDENCE: 0.9\nREPLY: x");
        say(phone, "Quiero un corte");
        LocalDate today = LocalDate.now(ASUNCION);
        List<Instant> twenty = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            twenty.add(today.plusDays(1).atTime(0, 0).plusMinutes(30L * i).atZone(ASUNCION).toInstant());
        }
        when(appointmentService.findAvailableSlots(eq(1L), eq(3L), eq(4L), eq(today), eq(20)))
                .thenReturn(List.of());
        when(appointmentService.findAvailableSlots(eq(1L), eq(3L), eq(4L), eq(today.plusDays(1)), eq(20)))
                .thenReturn(twenty);
        lenientAi("¿Qué horarios tienen?", "INTENT: CHECK_AVAILABILITY\nCONFIDENCE: 0.8\nREPLY: no importa");

        String reply = say(phone, "¿Qué horarios tienen?").getReply();

        assertThat(reply).contains("al menos").contains("horarios más");
    }

    @Test
    void multipleEmployeesAreListedWithTheirOwnCompleteSlots() {
        String phone = "+595981910004";
        Service corte = corteService();
        Employee juan = employee(3L, "Juan", "Gómez", corte);
        Employee ana = employee(7L, "Ana", "Paz", corte);
        startCorteTomorrow(phone, juan, ana);
        when(appointmentService.findAvailableSlots(eq(1L), eq(3L), eq(4L), eq(tomorrow()), eq(48)))
                .thenReturn(tomorrowSlots(LocalTime.of(8, 0), 8));
        when(appointmentService.findAvailableSlots(eq(1L), eq(7L), eq(4L), eq(tomorrow()), eq(48)))
                .thenReturn(tomorrowSlots(LocalTime.of(14, 0), 3));
        lenientAi("¿Qué horarios tienen?", "INTENT: CHECK_AVAILABILITY\nCONFIDENCE: 0.8\nREPLY: no importa");

        String reply = say(phone, "¿Qué horarios tienen?").getReply();

        assertThat(reply).contains("Juan Gómez").contains("Ana Paz");
        assertThat(reply).contains("11:30").contains("• Por la tarde: 14:00, 14:30, 15:00");
        assertThat(reply).doesNotContain("más horarios");
        assertThat(reply).contains("¿Con quién y qué horario preferís?");
    }

    // Compatibilidad con GS-BOT-006: tras ver la lista de mañana, basta con responder una hora.
    @Test
    void afterTheAvailabilityListAJustAnHourReplyChecksThatHourTomorrow() {
        String phone = "+595981910005";
        Employee juan = employee(3L, "Juan", "Gómez", corteService());
        startCorteTomorrow(phone, juan);
        when(appointmentService.findAvailableSlots(eq(1L), eq(3L), eq(4L), eq(tomorrow()), eq(48)))
                .thenReturn(tomorrowSlots(LocalTime.of(8, 0), 8));
        lenientAi("¿Qué horarios tienen?", "INTENT: CHECK_AVAILABILITY\nCONFIDENCE: 0.8\nREPLY: no importa");
        say(phone, "¿Qué horarios tienen?");
        assertThat(statesByKey.get(key(1L, phone)).getPendingDate()).isEqualTo(tomorrow());

        ConversationResponse reply = say(phone, "11hs");

        assertThat(reply.getReply()).contains("¿Confirmás?").contains("11:00");
        verify(appointmentService).isAvailable(eq(1L), eq(3L), nullable(Long.class), eq(tomorrowAt(11)));
        verify(appointmentService, never()).create(any(), any());
    }
}
