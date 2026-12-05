package com.victor.appointmentmanager.api.modules.ai.service.impl;

import com.victor.appointmentmanager.api.common.exception.BusinessException;
import com.victor.appointmentmanager.api.common.exception.ResourceNotFoundException;
import com.victor.appointmentmanager.api.modules.customers.exception.CustomerNotFoundException;
import com.victor.appointmentmanager.api.modules.ai.client.AiProvider;
import com.victor.appointmentmanager.api.modules.ai.datetime.BusinessDateTimeResolver;
import com.victor.appointmentmanager.api.modules.ai.dto.request.ConversationRequest;
import com.victor.appointmentmanager.api.modules.ai.dto.response.ConversationResponse;
import com.victor.appointmentmanager.api.modules.ai.entity.ConversationState;
import com.victor.appointmentmanager.api.modules.ai.enums.ConfirmationSignal;
import com.victor.appointmentmanager.api.modules.ai.enums.ConversationIntent;
import com.victor.appointmentmanager.api.modules.ai.enums.ConversationStage;
import com.victor.appointmentmanager.api.modules.ai.enums.PendingOperation;
import com.victor.appointmentmanager.api.modules.ai.enums.PendingOperation;
import com.victor.appointmentmanager.api.modules.ai.exception.AmbiguousTimeException;
import com.victor.appointmentmanager.api.modules.ai.exception.MissingTimeException;
import com.victor.appointmentmanager.api.modules.ai.exception.UnresolvedTimeException;
import com.victor.appointmentmanager.api.modules.ai.format.ConversationReplyFormatter;
import com.victor.appointmentmanager.api.modules.ai.format.GuaraniAmountFormatter;
import com.victor.appointmentmanager.api.modules.ai.prompt.SystemPromptBuilder;
import com.victor.appointmentmanager.api.modules.ai.service.ConversationService;
import com.victor.appointmentmanager.api.modules.appointments.dto.request.CreateAppointmentRequest;
import com.victor.appointmentmanager.api.modules.appointments.dto.response.AppointmentResponse;
import com.victor.appointmentmanager.api.modules.appointments.enums.AppointmentStatus;
import com.victor.appointmentmanager.api.modules.appointments.service.AppointmentService;
import com.victor.appointmentmanager.api.modules.appointments.exception.AppointmentNotFoundException;
import com.victor.appointmentmanager.api.modules.appointments.exception.AppointmentNotModifiableException;
import com.victor.appointmentmanager.api.modules.appointments.service.AvailabilityCheck;
import com.victor.appointmentmanager.api.modules.appointments.exception.AppointmentNotFoundException;
import com.victor.appointmentmanager.api.modules.appointments.exception.AppointmentNotModifiableException;
import com.victor.appointmentmanager.api.modules.appointments.service.AvailabilityCheck;
import com.victor.appointmentmanager.api.modules.appointments.service.AvailabilityReason;
import com.victor.appointmentmanager.api.modules.customers.entity.Customer;
import com.victor.appointmentmanager.api.modules.employees.entity.Employee;
import com.victor.appointmentmanager.api.modules.employees.repository.EmployeeRepository;
import com.victor.appointmentmanager.api.modules.schedule.entity.Schedule;
import com.victor.appointmentmanager.api.modules.schedule.repository.ScheduleRepository;
import com.victor.appointmentmanager.api.modules.services.entity.Service;
import com.victor.appointmentmanager.api.modules.services.repository.ServiceRepository;
import com.victor.appointmentmanager.api.security.CurrentUserProvider;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Orquestador del flujo conversacional. Decide QUÉ responder y en qué orden pedir cada dato;
 * delega el CÓMO redactarlo a {@link ConversationReplyFormatter} y el "¿está disponible?" a la
 * única fuente de verdad de disponibilidad, {@link AppointmentService#isAvailable}, la misma que
 * usa la revalidación final antes de crear una cita.
 *
 * <p>Customer nunca es un prerequisito para conversar ni para armar el borrador de reserva:
 * servicio, fecha/hora y profesional se recolectan igual con o sin Customer identificado. La
 * identidad solo entra en juego al confirmar (ver {@link #respondToConfirmationStage}) y, si el
 * Customer todavía no existe, se resuelve en una única etapa dedicada,
 * {@link ConversationStage#AWAITING_CUSTOMER_NAME}, después de la confirmación positiva — nunca
 * antes, y nunca por el solo hecho de que el teléfono sea desconocido.</p>
 */
@Slf4j
@org.springframework.stereotype.Service
@RequiredArgsConstructor
public class ConversationServiceImpl implements ConversationService {

    private static final String NONE_MARKER = "NONE";
    private static final String REPLY_MARKER = "REPLY:";
    /** Ejemplos compartidos por varias preguntas (ver ConversationReplyFormatter#withExample). */
    private static final String BOOKING_EXAMPLE = "\"quiero un turno mañana a las 15\"";
    private static final String TIME_EXAMPLE = "\"15:00\" o \"10:30\"";
    private static final String MENU_EXAMPLE = "\"menú\" para ver las opciones.";
    private static final String NAME_EXAMPLE = "\"Ana Gómez\"";

    private static final String DEFAULT_REPLY = ConversationReplyFormatter.withExample(
            "Disculpá, no pude procesar tu mensaje en este momento. ¿Podés reformularlo?",
            BOOKING_EXAMPLE + " o \"menú\"");

    private static final String ASK_NAME_BEFORE_BOOKING_REPLY = ConversationReplyFormatter.withExample(
            "Perfecto 👌 Antes de confirmar, ¿Cuál es tu nombre?", NAME_EXAMPLE);
    private static final String ASK_NAME_AGAIN_REPLY = ConversationReplyFormatter.withExample(
            "Todavía no reservé nada. ¿Me decís tu nombre? Si preferís no reservar, escribí \"cancelar\".",
            NAME_EXAMPLE);
    private static final String NOT_BOOKED_YET_PREFIX = "Todavía no reservé nada. ";
    private static final String ASK_DATE_REPLY = ConversationReplyFormatter.withExample(
            "¿Para cuándo te gustaría el turno?",
            "\"mañana a las 15\", \"el viernes a las 10\" o solo el día, como \"el martes\"");
    private static final String ASK_TIME_REPLY = ConversationReplyFormatter.withExample(
            "¿A qué hora te gustaría?", TIME_EXAMPLE);
    private static final String SERVICE_NOT_FOUND_REPLY =
            "No encontré ese servicio en nuestro catálogo. ¿Podés confirmarme el nombre exacto?";
    /**
     * Nombre de profesional mencionado por el cliente que no coincide con ningún Employee activo
     * del negocio (no confundir con "existe pero no está libre a esa hora/no realiza el servicio":
     * esos casos usan {@link ConversationReplyFormatter#formatUnavailableReason}, que sí conoce la
     * causa real).
     */
    private static final String EMPLOYEE_NOT_FOUND_REPLY =
            "No encontré a ese profesional en nuestro equipo. ¿Podés confirmarme el nombre?";
    private static final String SPACE_NOT_FOUND_REPLY =
            "No encontré ese lugar. ¿Podés confirmarme el nombre?";
    // En estas respuestas el borrador ya se descartó: el ejemplo pide la reserva completa.
    private static final String BOOKING_FAILED_REPLY = ConversationReplyFormatter.withExample(
            "No pudimos completar la reserva en este momento. ¿Querés intentar con otro horario?",
            BOOKING_EXAMPLE);
    private static final String SLOT_NO_LONGER_AVAILABLE_REPLY = ConversationReplyFormatter.withExample(
            "Ese horario acaba de dejar de estar disponible. ¿Quieres elegir otra hora?", BOOKING_EXAMPLE);
    private static final String BOOKING_CANCELLED_REPLY = ConversationReplyFormatter.withExample(
            "Sin problema, cancelé la propuesta. ¿En qué más puedo ayudarte?", MENU_EXAMPLE);
    private static final String ASK_OTHER_TIME_REPLY = "Sin problema. ¿Qué otro horario prefieres?";
    private static final String ASK_OTHER_EMPLOYEE_REPLY = "Sin problema. ¿Con qué otro profesional prefieres?";
    private static final String STALE_DRAFT_REPLY = ConversationReplyFormatter.withExample(
            "Se me perdieron los datos de la reserva. ¿Podés indicarme de nuevo el servicio y el horario?",
            BOOKING_EXAMPLE);
    private static final String PROPOSAL_EXPIRED_REPLY = ConversationReplyFormatter.withExample(
            "Esa propuesta ya venció. ¿Querés que revisemos de nuevo el horario?", BOOKING_EXAMPLE);
    private static final String INVALID_TIME_REPLY = ConversationReplyFormatter.withExample(
            "Esa hora no es válida. ¿A qué hora te gustaría?", TIME_EXAMPLE);
    private static final String ASK_OTHER_DATE_REPLY = ConversationReplyFormatter.withExample(
            "Sin problema. ¿Para qué día te gustaría?", "\"mañana\" o \"el viernes\"");
    /** El cliente pide expresamente cambiar de día (no solo de hora): no se conserva la fecha. */
    private static final Pattern EXPLICIT_DATE_CHANGE_REQUEST = Pattern.compile(
            "(?i)otr[oa]\\s+(?:d[ií]a|fecha)|cambiar\\s+(?:el\\s+|de\\s+)?d[ií]a");
    private static final String NO_APPOINTMENT_FOUND_REPLY =
            "No encontré ninguna reserva asociada a este número.";

    private static final double CONFIRMED_BOOKING_CONFIDENCE = 1.0;
    private static final double DETERMINISTIC_CONFIDENCE = 1.0;

    /** Cuántos días hacia adelante se recorren para armar una lista de disponibilidad sin fecha fija. */
    private static final int MAX_AVAILABILITY_DAYS_LOOKAHEAD = 7;
    /**
     * Cuántos horarios reales se le piden como máximo a AppointmentService por profesional/día. NO
     * es el tope de presentación (eso vive en ConversationReplyFormatter#MAX_SLOTS_PER_PERIOD, que
     * recorta por franja Mañana/Tarde): este valor solo evita traer una cantidad desmedida de
     * horarios de un día con jornada muy extensa, sin cortar arbitrariamente antes de llegar a la
     * tarde (antes era 5, lo que en la práctica truncaba casi siempre en horarios de la mañana).
     */
    private static final int MAX_AVAILABILITY_SLOTS_PER_EMPLOYEE = 20;
    /**
     * Tope de la consulta de UN día: 48 = 24 h / paso de 30 min de AppointmentService, o sea todos
     * los arranques posibles en un día. Un día pedido con fecha explícita nunca queda cortado por
     * este tope.
     */
    private static final int MAX_AVAILABILITY_SLOTS_PER_DAY = 48;

    /**
     * Referencias pronominales al último profesional mencionado en la conversación ("con él",
     * "con ella", "el mismo", "ese profesional"), usadas cuando la IA no extrajo un EMPLOYEE_NAME
     * explícito en este turno. No sustituye NLP: es una resolución mínima y determinística contra
     * {@link ConversationState#getLastReferencedEmployeeId()}.
     */
    private static final Pattern EMPLOYEE_PRONOUN_REFERENCE = Pattern.compile(
            "(?i)\\bcon\\s+(?:el|él|ella|el\\s+mismo|la\\s+misma)\\b|\\b(?:ese|esa)\\s+(?:profesional|empleado|empleada)\\b");

    /**
     * Pedido explícito de reiniciar el flujo de reserva ("empezar de nuevo", "otra reserva",
     * etc.), reconocido fuera de AWAITING_CONFIRMATION (ahí ya lo cubre {@link ConfirmationClassifier}).
     * Solo limpia el borrador de reserva; nunca la identidad del Customer.
     */
    private static final Pattern EXPLICIT_RESTART_REQUEST = Pattern.compile(
            "(?i)\\bempezar\\s+de\\s+nuevo\\b|\\b(?:nueva|otra)\\s+reserva\\b|\\breiniciar\\b|"
                    + "\\bcomenzar\\s+otra\\s+vez\\b");

    private final AiProvider aiProvider;
    private final SystemPromptBuilder systemPromptBuilder;
    private final BusinessRepository businessRepository;
    private final ServiceRepository serviceRepository;
    private final EmployeeRepository employeeRepository;
    private final ScheduleRepository scheduleRepository;
    private final AppointmentService appointmentService;
    private final CurrentUserProvider currentUserProvider;
    private final BusinessDateTimeResolver businessDateTimeResolver;
    private final ConversationStateStore conversationStateStore;
    private final CustomerIdentityResolver customerIdentityResolver;
    private final ConfirmationClassifier confirmationClassifier;
    private final ConversationReplyFormatter replyFormatter;
    private final GuaraniAmountFormatter guaraniAmountFormatter;

    @Override
    public ConversationResponse processAuthenticatedConversation(ConversationRequest request) {
        return process(currentUserProvider.getCurrentBusinessId(), request.getCustomerPhone(), request.getMessage());
    }

    @Override
    public ConversationResponse processChannelConversation(Long businessId, String customerPhone, String message) {
        return process(businessId, customerPhone, message);
    }

    private ConversationResponse process(Long businessId, String customerPhone, String message) {
        Business business = findActiveBusinessOrThrow(businessId);
        ConversationState state = conversationStateStore.loadOrCreate(businessId, customerPhone);

        ConversationResponse response = isResetCommand(message)
                ? handleResetCommand(business, customerPhone, state)
                : route(business, message, state);

        saveState(state, response);
        return response;
    }

    /**
     * Si ya se creó o modificó una cita, un fallo al guardar el estado no puede ocultarlo: el cliente
     * recibe igual la confirmación, en vez de un aviso de error que lo haría repetir la operación.
     */
    private void saveState(ConversationState state, ConversationResponse response) {
        try {
            conversationStateStore.save(state);
        } catch (RuntimeException ex) {
            if (response.getAppointmentId() == null) {
                throw ex;
            }
            log.error("No se pudo guardar el estado tras operar sobre una cita. businessId={}, appointmentId={}, "
                            + "exceptionType={}, exceptionMessage={}",
                    state.getBusinessId(), response.getAppointmentId(), ex.getClass().getSimpleName(),
                    ex.getMessage());
        }
    }

    // ---------------------------------------------------------------------------------------
    // Comandos internos de QA (/reset, /terminate): se procesan antes que cualquier otra cosa
    // — nunca llegan a OpenAI ni a la clasificación de intención/extracción de entidades — para
    // poder limpiar manualmente el ConversationState de un business+senderPhone entre escenarios
    // de prueba, sin tocar Customer/Appointments/whatsapp_inbound_events ni el timeout automático.
    // ---------------------------------------------------------------------------------------

    private static final Set<String> RESET_COMMANDS = Set.of("/reset", "/terminate");
    private static final String CONVERSATION_RESET_REPLY = "Conversación reiniciada.";

    private boolean isResetCommand(String message) {
        return message != null && RESET_COMMANDS.contains(message.trim().toLowerCase(Locale.ROOT));
    }

    private ConversationResponse handleResetCommand(Business business, String customerPhone, ConversationState state) {
        log.info("Conversation reset requested. businessId={}, senderPhone={}",
                business.getId(), maskPhone(customerPhone));
        state.resetForNewConversation();
        return new ConversationResponse(CONVERSATION_RESET_REPLY, ConversationIntent.UNKNOWN,
                DETERMINISTIC_CONFIDENCE, null);
    }

    private static final int VISIBLE_PHONE_SUFFIX_LENGTH = 3;

    private static String maskPhone(String phone) {
        if (phone == null || phone.length() <= VISIBLE_PHONE_SUFFIX_LENGTH) {
            return "***";
        }
        String suffix = phone.substring(phone.length() - VISIBLE_PHONE_SUFFIX_LENGTH);
        return "*".repeat(phone.length() - VISIBLE_PHONE_SUFFIX_LENGTH) + suffix;
    }

    // ---------------------------------------------------------------------------------------
    // Enrutamiento principal — un único despacho por stage, sin bifurcar por identidad
    // ---------------------------------------------------------------------------------------

    private ConversationResponse route(Business business, String message, ConversationState state) {
        Optional<Customer> existingCustomer = customerIdentityResolver.findActive(business.getId(), state.getCustomerPhone());
        existingCustomer.ifPresent(customer -> state.setCustomerId(customer.getId()));

        if (state.isExpiredPendingConfirmation()) {
            state.setExpiredPendingConfirmation(false);
            if (confirmationClassifier.classify(message) == ConfirmationSignal.POSITIVE) {
                // Un "sí" desfasado no debe crear una cita a ciegas: el borrador ya se limpió al
                // cargar el estado (expiró), así que no hay nada seguro que confirmar.
                return finish(state, business, PROPOSAL_EXPIRED_REPLY, ConversationIntent.REJECT_APPOINTMENT,
                        DETERMINISTIC_CONFIDENCE, null);
            }
            // Cualquier otro mensaje (uno nuevo con intención propia, un saludo, etc.) sigue el
            // flujo normal ya con el borrador limpio, sin arrastrar la propuesta vencida.
        }

        // Menú principal: el indicador persistido vale solo para ESTE mensaje (se apaga siempre).
        boolean menuWasPending = state.isMenuPending();
        state.setMenuPending(false);
        if (isMenuCommand(message)) {
            return respondToMenuCommand(business, state);
        }
        if (menuWasPending && isMenuContextFree(state)) {
            Optional<ConversationResponse> selection = respondToMenuSelection(business, message, state, existingCustomer);
            if (selection.isPresent()) {
                return selection.get();
            }
        }

        if (state.getStage().isPendingOperationStage()) {
            return respondToPendingOperation(business, message, state, existingCustomer);
        }

        if (state.getStage() == ConversationStage.AWAITING_CONFIRMATION) {
            return respondToConfirmationStage(business, message, state, existingCustomer);
        }

        if (state.getStage() == ConversationStage.AWAITING_CUSTOMER_NAME) {
            return respondToCustomerNameStage(business, message, state);
        }

        return respondCollecting(business, message, state, existingCustomer);
    }

    // ---------------------------------------------------------------------------------------
    // Slot-filling: Customer identificado o no siguen exactamente el mismo camino. Solo
    // RESCHEDULE/CANCEL necesitan un Customer real, porque operan sobre una cita ya existente.
    // ---------------------------------------------------------------------------------------

    private ConversationResponse respondCollecting(Business business, String message, ConversationState state,
                                                     Optional<Customer> existingCustomer) {
        if (isExplicitCancellation(state, message)) {
            state.clearBookingDraft();
            return finish(state, business, BOOKING_CANCELLED_REPLY, ConversationIntent.REJECT_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE, null);
        }
        if (EXPLICIT_RESTART_REQUEST.matcher(message).find()) {
            state.clearBookingDraft();
        }
        if (EXPLICIT_DATE_CHANGE_REQUEST.matcher(message).find()) {
            // "otro día": se descarta la fecha conservada; si el mismo mensaje trae una nueva, la IA la extrae.
            state.setPendingDate(null);
            state.setPendingStartAt(null);
        }

        Optional<DispatchOutcome> units = applyUnitsFromMessage(business, state, message);
        if (units.isPresent()) {
            return finishFromOutcome(state, business, units.get(), ConversationIntent.BOOK_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE);
        }

        // Resolución determinista PRIMERO: si todavía no hay servicio elegido y el mensaje
        // coincide, exacto y normalizado, con un único Service activo, se resuelve sin pasar por
        // la IA — antes de que cualquier clasificación de intent (incluido un LIST_SERVICES mal
        // asignado a una respuesta corta) pueda cortar el flujo. Ver matchSingleActiveService.
        if (!state.hasPendingService() && state.hasOfferedServices()) {
            Optional<ConversationResponse> numeric = respondToNumericServiceSelection(business, message, state);
            if (numeric.isPresent()) {
                return numeric.get();
            }
        }

        if (!state.hasPendingService()) {
            Optional<Service> directMatch = matchSingleActiveService(business.getId(), message);
            if (directMatch.isPresent()) {
                state.setPendingServiceId(directMatch.get().getId());
                DispatchOutcome outcome = advanceBookingFlow(business, state);
                return finishFromOutcome(state, business, outcome, ConversationIntent.BOOK_APPOINTMENT,
                        DETERMINISTIC_CONFIDENCE);
            }
        }

        // Hora suelta ("19hs", "18", "a las 18"...) con fecha ya elegida y horario pendiente: se
        // resuelve en Java, sin depender de que la IA la normalice.
        if (state.getPendingDate() != null && state.getPendingStartAt() == null) {
            Optional<DispatchOutcome> bareTime = applyBareTime(business, state, message);
            if (bareTime.isPresent()) {
                return finishFromOutcome(state, business, bareTime.get(), ConversationIntent.BOOK_APPOINTMENT,
                        DETERMINISTIC_CONFIDENCE);
            }
        }

        ParsedAiReply parsed = askAi(business, state, message);

        if (parsed.intent() == ConversationIntent.LIST_SERVICES) {
            return finish(state, business, serviceCatalogReply(business, state),
                    ConversationIntent.LIST_SERVICES, parsed.confidence(), null);
        }

        if (parsed.intent() == ConversationIntent.CHECK_AVAILABILITY) {
            return handleCheckAvailability(business, state, parsed, message);
        }

        if (parsed.intent() == ConversationIntent.RESCHEDULE_APPOINTMENT
                || parsed.intent() == ConversationIntent.CANCEL_APPOINTMENT) {
            if (existingCustomer.isEmpty()) {
                return finish(state, business, NO_APPOINTMENT_FOUND_REPLY, parsed.intent(), parsed.confidence(), null);
            }
            // Solo INICIA el flujo (identifica una cita propia y pide confirmación): ni el REPLY ni el
            // APPOINTMENT_ID de la IA se usan, y no se modifica nada todavía.
            return startAppointmentOperation(business, state, existingCustomer.get(), parsed);
        }

        String mergeFailure = mergeParsedIntoDraft(state, business, parsed, message);
        if (mergeFailure != null) {
            return finish(state, business, mergeFailure, ConversationIntent.BOOK_APPOINTMENT,
                    parsed.confidence(), null);
        }

        if (parsed.intent() == ConversationIntent.GREETING && !hasBookingDraftProgress(state)) {
            return respondToPureGreeting(business, state, parsed);
        }

        if (parsed.intent() != ConversationIntent.BOOK_APPOINTMENT && !hasBookingDraftProgress(state)) {
            // Charla libre (pregunta general, UNKNOWN) sin ningún dato de reserva ni intención
            // explícita de reservar: se usa el texto de la IA tal cual, no hay nada que resolver
            // en el flujo de reserva todavía. Un BOOK_APPOINTMENT explícito SIEMPRE entra al
            // flujo (aunque no haya extraído ningún dato) para mostrar el catálogo de una vez
            // en vez de responder con una pregunta genérica de la IA.
            return finish(state, business, parsed.reply(), parsed.intent(), parsed.confidence(), null);
        }

        DispatchOutcome outcome = advanceBookingFlow(business, state);
        return finishFromOutcome(state, business, outcome, ConversationIntent.BOOK_APPOINTMENT, parsed.confidence());
    }

    /**
     * Selección de servicio por número ("1", "2."), solo mientras hay un catálogo numerado
     * pendiente de respuesta (ConversationState#offeredServiceIds) y aún no hay servicio elegido.
     * El número es la posición en el catálogo que se le mostró a ese cliente, no un id de base de
     * datos. Devuelve vacío si el mensaje no es un entero (sigue el flujo normal, incluida la
     * selección por nombre). Un entero fuera de rango, o cuyo servicio ya no está activo en este
     * negocio, vuelve a mostrar el catálogo actualizado sin tocar el resto del borrador.
     */
    private Optional<ConversationResponse> respondToNumericServiceSelection(Business business, String message,
                                                                           ConversationState state) {
        Matcher matcher = SERVICE_OPTION_NUMBER.matcher(message == null ? "" : message);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        List<Long> offered = state.offeredServiceIdList();
        int option = Integer.parseInt(matcher.group(1));

        Optional<Service> chosen = option >= 1 && option <= offered.size()
                ? serviceRepository.findByIdAndBusinessIdAndActiveTrue(offered.get(option - 1), business.getId())
                : Optional.empty();

        if (chosen.isEmpty()) {
            List<Service> current = activeServices(business.getId());
            state.offerServices(current.stream().map(Service::getId).toList());
            return Optional.of(finish(state, business, replyFormatter.serviceListAfterInvalidOption(business, current),
                    ConversationIntent.BOOK_APPOINTMENT, DETERMINISTIC_CONFIDENCE, null));
        }

        state.setPendingServiceId(chosen.get().getId());
        DispatchOutcome outcome = advanceBookingFlow(business, state);
        return Optional.of(finishFromOutcome(state, business, outcome, ConversationIntent.BOOK_APPOINTMENT,
                DETERMINISTIC_CONFIDENCE));
    }

    /** Arma el catálogo numerado y guarda la correspondencia número→serviceId que se mostró. */
    private String serviceCatalogReply(Business business, ConversationState state) {
        List<Service> services = activeServices(business.getId());
        state.offerServices(services.stream().map(Service::getId).toList());
        return replyFormatter.serviceList(business, services);
    }

    // ---------------------------------------------------------------------------------------
    // Menú principal (GS-BOT-003)
    //  - Los números 1..4 solo se interpretan si state.menuPending (el menú fue lo último mostrado)
    //    Y no hay borrador, catálogo numerado ni operación pendiente. menuPending se apaga al
    //    procesar cualquier mensaje, así que no puede "filtrarse" a otras etapas.
    //  - Comando "menú"/"menu" con una gestión en curso: NO descarta ni reemplaza nada y NO activa
    //    menuPending (para que un número nunca dispare una operación distinta a la pendiente);
    //    solo explica cómo continuar o abandonar. Sin gestión en curso muestra el menú.
    //  - Un saludo con una gestión en curso no reinicia nada (sigue el flujo previo).
    // ---------------------------------------------------------------------------------------

    private static final Set<String> MENU_COMMANDS = Set.of("menu", "menú");
    private static final String MENU_BUSY_REPLY =
            "Tenés una gestión en curso y no la descarté. Seguí respondiendo a lo último que te pedí, "
                    + "o escribí \"no\" o \"cancelar\" para dejarla. Después escribí *menú* para ver las opciones.";

    private boolean isMenuCommand(String message) {
        if (message == null) {
            return false;
        }
        String cleaned = message.trim().toLowerCase(Locale.ROOT).replaceAll("^[^\\p{L}]+|[^\\p{L}]+$", "");
        return MENU_COMMANDS.contains(cleaned);
    }

    /** Sin borrador de reserva, catálogo numerado ni operación sobre una cita pendiente. */
    private boolean isMenuContextFree(ConversationState state) {
        return state.getStage() == ConversationStage.COLLECTING
                && !state.hasPendingOperation()
                && !hasBookingDraftProgress(state)
                && !state.hasOfferedServices();
    }

    private ConversationResponse showMenu(Business business, ConversationState state, String reply) {
        state.setMenuPending(true);
        state.setGreeted(true); // el texto ya incluye (o no necesita) la presentación
        return finish(state, business, reply, ConversationIntent.GREETING, DETERMINISTIC_CONFIDENCE, null);
    }

    private ConversationResponse respondToMenuCommand(Business business, ConversationState state) {
        if (!isMenuContextFree(state)) {
            return finish(state, business, MENU_BUSY_REPLY, ConversationIntent.UNKNOWN,
                    DETERMINISTIC_CONFIDENCE, null);
        }
        return showMenu(business, state, state.isGreeted()
                ? replyFormatter.menuOptions() : replyFormatter.welcomeMenu(business));
    }

    /** Resuelve "1".."4" del menú pendiente en Java; vacío si el mensaje no es un número (sigue el flujo normal). */
    private Optional<ConversationResponse> respondToMenuSelection(Business business, String message,
                                                                  ConversationState state,
                                                                  Optional<Customer> existingCustomer) {
        Matcher matcher = SERVICE_OPTION_NUMBER.matcher(message == null ? "" : message);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        int option = Integer.parseInt(matcher.group(1));
        switch (option) {
            case 1 -> {
                DispatchOutcome outcome = advanceBookingFlow(business, state);
                return Optional.of(finishFromOutcome(state, business, outcome, ConversationIntent.BOOK_APPOINTMENT,
                        DETERMINISTIC_CONFIDENCE));
            }
            case 2, 3 -> {
                PendingOperation operation = option == 2 ? PendingOperation.CANCEL : PendingOperation.RESCHEDULE;
                if (existingCustomer.isEmpty()) {
                    return Optional.of(finish(state, business, NO_APPOINTMENT_FOUND_REPLY, intentOf(operation),
                            DETERMINISTIC_CONFIDENCE, null));
                }
                return Optional.of(startAppointmentOperation(business, state, existingCustomer.get(), operation, null));
            }
            case 4 -> {
                List<Schedule> schedules = scheduleRepository.findActiveByBusiness(business.getId(), null, null)
                        .stream().filter(s -> Boolean.TRUE.equals(s.getEmployee().getActive())).toList();
                return Optional.of(finish(state, business, replyFormatter.businessInfo(business, schedules),
                        ConversationIntent.UNKNOWN, DETERMINISTIC_CONFIDENCE, null));
            }
            default -> {
                return Optional.of(showMenu(business, state, replyFormatter.invalidMenuOption()));
            }
        }
    }

    private ConversationResponse respondToPureGreeting(Business business, ConversationState state, ParsedAiReply parsed) {
        if (isMenuContextFree(state)) {
            return showMenu(business, state, state.isGreeted()
                    ? replyFormatter.menuOptions() : replyFormatter.welcomeMenu(business));
        }
        if (state.isGreeted()) {
            return finish(state, business, parsed.reply(), ConversationIntent.GREETING, parsed.confidence(), null);
        }
        // "Hola" puro en conversación limpia: se responde con un saludo determinístico en vez de
        // confiar en el texto libre de la IA. state.greeted se marca aquí (no en withGreeting) para
        // que el saludo no se anteponga dos veces, ya que este texto ya lo incluye.
        state.setGreeted(true);
        return finish(state, business, replyFormatter.pureGreeting(business), ConversationIntent.GREETING,
                parsed.confidence(), null);
    }

    private boolean hasBookingDraftProgress(ConversationState state) {
        return state.hasPendingService() || state.hasPendingEmployee()
                || state.getPendingStartAt() != null || state.getPendingDate() != null;
    }

    /**
     * Cancelación explícita ("cancelar", "ya no quiero", "olvídalo") mientras se está
     * recopilando una reserva (fuera de AWAITING_CONFIRMATION, que ya la maneja
     * {@code respondToConfirmationStage}, y fuera de AWAITING_CUSTOMER_NAME, que nunca llega a
     * este método). Se decide en backend con el mismo clasificador determinístico que la
     * confirmación, nunca dejando que la IA decida si el cliente canceló.
     */
    private boolean isExplicitCancellation(ConversationState state, String message) {
        return hasBookingDraftProgress(state)
                && confirmationClassifier.classify(message) == ConfirmationSignal.NEGATIVE_FULL;
    }

    // ---------------------------------------------------------------------------------------
    // Confirmación obligatoria antes de crear (requisito crítico)
    // ---------------------------------------------------------------------------------------

    private ConversationResponse respondToConfirmationStage(Business business, String message,
                                                              ConversationState state,
                                                              Optional<Customer> customerOpt) {
        ConfirmationSignal signal = confirmationClassifier.classify(message);

        if (signal == ConfirmationSignal.POSITIVE) {
            if (customerOpt.isPresent()) {
                DispatchOutcome outcome = handleConfirmation(business, customerOpt.get(), state);
                return finishFromOutcome(state, business, outcome, ConversationIntent.CONFIRM_APPOINTMENT,
                        DETERMINISTIC_CONFIDENCE);
            }
            // Propuesta completa confirmada, pero el Customer todavía no existe: se pide el nombre
            // sin tocar el borrador ni volver a preguntar "¿Confirmás?" más adelante.
            state.setStage(ConversationStage.AWAITING_CUSTOMER_NAME);
            return finish(state, business, ASK_NAME_BEFORE_BOOKING_REPLY, ConversationIntent.BOOK_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE, null);
        }

        if (signal != ConfirmationSignal.UNRECOGNIZED) {
            String reply = handleNegative(signal, state, business, message);
            return finish(state, business, reply, ConversationIntent.REJECT_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE, null);
        }

        DispatchOutcome outcome = handleModification(business, state, message,
                () -> repeatProposal(business, state));
        return finishFromOutcome(state, business, outcome, ConversationIntent.BOOK_APPOINTMENT,
                DETERMINISTIC_CONFIDENCE);
    }

    private DispatchOutcome handleConfirmation(Business business, Customer customer, ConversationState state) {
        if (!state.hasPendingService() || !state.hasPendingEmployee() || state.getPendingStartAt() == null) {
            state.clearBookingDraft();
            return DispatchOutcome.reply(STALE_DRAFT_REPLY);
        }

        CreateAppointmentRequest createRequest = new CreateAppointmentRequest();
        createRequest.setCustomerId(customer.getId());
        createRequest.setEmployeeId(state.getPendingEmployeeId());
        createRequest.setServiceId(state.getPendingServiceId());
        createRequest.setStartAt(state.getPendingStartAt());
        if (state.getPendingUnits() != null) {
            createRequest.setUnits(state.getPendingUnits());
        }

        log.info("Confirmación positiva: revalidando y creando cita. businessId={}, customerId={}, "
                        + "employeeId={}, serviceId={}, startAt={}",
                business.getId(), customer.getId(), state.getPendingEmployeeId(), state.getPendingServiceId(),
                state.getPendingStartAt());

        AppointmentResponse response;
        try {
            response = appointmentService.create(business.getId(), createRequest);
        } catch (CustomerNotFoundException ex) {
            // El cliente se eliminó entre su identificación y la confirmación. No es un problema del horario:
            // se conserva el borrador y se pide el nombre de nuevo, igual que cuando el cliente aún no existía.
            log.info("El cliente dejó de existir al confirmar; se solicita identificarlo de nuevo. businessId={}",
                    business.getId());
            state.setCustomerId(null);
            state.setStage(ConversationStage.AWAITING_CUSTOMER_NAME);
            return DispatchOutcome.reply(ASK_NAME_BEFORE_BOOKING_REPLY);
        } catch (BusinessException | ResourceNotFoundException ex) {
            log.info("Revalidación al confirmar rechazó la reserva. businessId={}, exceptionType={}, "
                            + "exceptionMessage={}",
                    business.getId(), ex.getClass().getSimpleName(), ex.getMessage());
            state.clearBookingDraft();
            return DispatchOutcome.reply(SLOT_NO_LONGER_AVAILABLE_REPLY);
        } catch (RuntimeException ex) {
            log.error("Error inesperado al confirmar una reserva. businessId={}, exceptionType={}, "
                            + "exceptionMessage={}",
                    business.getId(), ex.getClass().getSimpleName(), ex.getMessage());
            state.clearBookingDraft();
            return DispatchOutcome.reply(BOOKING_FAILED_REPLY);
        }

        if (response == null || response.getId() == null) {
            log.warn("AppointmentService.create devolvió una respuesta sin id al confirmar. businessId={}",
                    business.getId());
            state.clearBookingDraft();
            return DispatchOutcome.reply(BOOKING_FAILED_REPLY);
        }

        log.info("Reserva creada tras confirmación explícita. businessId={}, appointmentId={}",
                business.getId(), response.getId());
        state.clearBookingDraft();
        return DispatchOutcome.bookingConfirmed(response.getId(), replyFormatter.confirmationReply(business, response));
    }

    private String handleNegative(ConfirmationSignal signal, ConversationState state, Business business,
                                  String message) {
        return switch (signal) {
            case NEGATIVE_TIME -> {
                state.setStage(ConversationStage.COLLECTING);
                if (EXPLICIT_DATE_CHANGE_REQUEST.matcher(message == null ? "" : message).find()) {
                    state.setPendingStartAt(null);
                    state.setPendingDate(null);
                    yield ASK_OTHER_DATE_REPLY;
                }
                String reply = state.getPendingStartAt() == null
                        ? ConversationReplyFormatter.withExample(ASK_OTHER_TIME_REPLY, TIME_EXAMPLE)
                        : ConversationReplyFormatter.withExample(ASK_OTHER_TIME_REPLY, "\"" + replyFormatter.exampleTime(
                                state.getPendingStartAt().atZone(ZoneId.of(business.getTimezone()))) + "\"");
                clearTimeKeepingDate(state, business);
                yield reply;
            }
            case NEGATIVE_EMPLOYEE -> {
                Long rejectedId = state.getPendingEmployeeId();
                state.setPendingEmployeeId(null);
                state.setStage(ConversationStage.COLLECTING);
                if (business.isSpaceRental()) {
                    yield ConversationReplyFormatter.withExample(
                            "Sin problema. ¿Qué lugar preferís?", employeesForService(business.getId(),
                                    state.getPendingServiceId()).stream()
                                    .filter(employee -> !employee.getId().equals(rejectedId))
                                    .min(stableEmployeeOrder())
                                    .map(employee -> "\"" + replyFormatter.employeeDisplayName(employee) + "\"")
                                    .orElse("\"otro horario\""));
                }
                yield employeesForService(business.getId(), state.getPendingServiceId()).stream()
                        .filter(employee -> !employee.getId().equals(rejectedId))
                        .findFirst()
                        .map(employee -> ConversationReplyFormatter.withExample(ASK_OTHER_EMPLOYEE_REPLY,
                                "\"con " + replyFormatter.employeeDisplayName(employee) + "\""))
                        .orElse(ASK_OTHER_EMPLOYEE_REPLY);
            }
            default -> {
                state.clearBookingDraft();
                yield BOOKING_CANCELLED_REPLY;
            }
        };
    }

    /**
     * Mensaje que no es un sí ni un rechazo cuando ya hay una propuesta completa: se interpreta como un
     * posible cambio. Si no trae ninguno, decide {@code whenNothingChanged}.
     */
    private DispatchOutcome handleModification(Business business, ConversationState state, String message,
                                               Supplier<DispatchOutcome> whenNothingChanged) {
        // "mejor 2 horas" cambia la cantidad, no la hora de inicio: se mira antes que una hora suelta.
        Optional<DispatchOutcome> units = applyUnitsFromMessage(business, state, message);
        if (units.isPresent()) {
            return units.get();
        }
        Optional<DispatchOutcome> bareTime = applyBareTime(business, state, message);
        if (bareTime.isPresent()) {
            return bareTime.get();
        }

        ParsedAiReply parsed = askAi(business, state, message);

        boolean mentionedChange = parsed.serviceName() != null || parsed.employeeName() != null
                || parsed.startAtText() != null || (business.isSpaceRental() && parsed.hours() != null);
        if (!mentionedChange) {
            return whenNothingChanged.get();
        }

        Instant proposedStartAt = state.getPendingStartAt();
        String mergeFailure = mergeParsedIntoDraft(state, business, parsed, message);
        if (mergeFailure != null) {
            // El cliente pidió un cambio que no se pudo aplicar: la propuesta anterior deja de estar
            // pendiente, para que un "sí" posterior no la reserve.
            state.setStage(ConversationStage.COLLECTING);
            // Un horario nuevo que sí se pudo aplicar se conserva (solo faltaba aclarar un nombre).
            if (parsed.startAtText() != null && Objects.equals(proposedStartAt, state.getPendingStartAt())) {
                clearTimeKeepingDate(state, business);
            }
            return DispatchOutcome.reply(mergeFailure);
        }

        return advanceBookingFlow(business, state);
    }

    /** Vuelve a presentar la propuesta (revalidando disponibilidad) aclarando que no se reservó. */
    private DispatchOutcome repeatProposal(Business business, ConversationState state) {
        DispatchOutcome outcome = advanceBookingFlow(business, state);
        return state.getStage() == ConversationStage.AWAITING_CONFIRMATION
                ? DispatchOutcome.reply(NOT_BOOKED_YET_PREFIX + outcome.replyOverride())
                : outcome;
    }

    // ---------------------------------------------------------------------------------------
    // Etapa dedicada a resolver el nombre del cliente. Solo se llega aquí tras una confirmación
    // positiva con customerId nulo (ver respondToConfirmationStage), nunca antes. El cliente
    // todavía puede desistir o cambiar un dato: la cita solo se crea si el mensaje es un nombre.
    // ---------------------------------------------------------------------------------------

    private ConversationResponse respondToCustomerNameStage(Business business, String message, ConversationState state) {
        ConfirmationSignal signal = confirmationClassifier.classify(message);
        if (signal == ConfirmationSignal.POSITIVE) {
            return finish(state, business, ASK_NAME_AGAIN_REPLY, ConversationIntent.BOOK_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE, null);
        }
        if (signal != ConfirmationSignal.UNRECOGNIZED) {
            return finish(state, business, handleNegative(signal, state, business, message),
                    ConversationIntent.REJECT_APPOINTMENT, DETERMINISTIC_CONFIDENCE, null);
        }

        Optional<String> name = customerIdentityResolver.extractName(message);
        if (name.isEmpty()) {
            DispatchOutcome change = handleModification(business, state, message,
                    () -> DispatchOutcome.reply(ASK_NAME_AGAIN_REPLY));
            return finishFromOutcome(state, business, change, ConversationIntent.BOOK_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE);
        }

        Customer customer = customerIdentityResolver.createFromName(business, state.getCustomerPhone(), name.get());
        state.setCustomerId(customer.getId());

        // El borrador (servicio/profesional/horario) sigue intacto desde la confirmación positiva
        // anterior: se reusa exactamente el mismo método de creación, sin volver a preguntar
        // "¿Confirmás?".
        DispatchOutcome outcome = handleConfirmation(business, customer, state);
        return finishFromOutcome(state, business, outcome, ConversationIntent.CONFIRM_APPOINTMENT,
                DETERMINISTIC_CONFIDENCE);
    }

    // ---------------------------------------------------------------------------------------
    // Slot-filling de la reserva: se pregunta un único dato por turno
    // ---------------------------------------------------------------------------------------

    private DispatchOutcome advanceBookingFlow(Business business, ConversationState state) {
        state.setStage(ConversationStage.COLLECTING);

        if (state.hasPendingService()) {
            state.clearOfferedServices();
        }
        if (!state.hasPendingService()) {
            // Mostrar el catálogo real (con precio) en vez de una pregunta genérica.
            return DispatchOutcome.reply(serviceCatalogReply(business, state));
        }
        if (state.getPendingStartAt() == null) {
            // Sin fecha/hora todavía no tiene sentido preguntar profesional.
            return DispatchOutcome.reply(state.getPendingDate() != null ? ASK_TIME_REPLY : ASK_DATE_REPLY);
        }
        if (business.isSpaceRental() && state.getPendingUnits() == null) {
            // Alquiler: el cliente elige por cuánto tiempo, antes de buscar un espacio libre.
            return serviceRepository.findByIdAndBusinessIdAndActiveTrue(state.getPendingServiceId(), business.getId())
                    .map(service -> DispatchOutcome.reply(replyFormatter.askUnits(service, maxRentalUnits)))
                    .orElseGet(() -> DispatchOutcome.reply(BOOKING_FAILED_REPLY));
        }

        DispatchOutcome employeeIssue = resolveEmployeeForProposal(business, state);
        if (employeeIssue != null) {
            return employeeIssue;
        }

        Optional<Service> service = serviceRepository.findByIdAndBusinessIdAndActiveTrue(
                state.getPendingServiceId(), business.getId());
        Optional<Employee> employee = employeeRepository.findByIdAndBusinessIdAndActiveTrue(
                state.getPendingEmployeeId(), business.getId());
        if (service.isEmpty() || employee.isEmpty()) {
            state.clearBookingDraft();
            return DispatchOutcome.reply(BOOKING_FAILED_REPLY);
        }

        log.debug("Propuesta de reserva presentada. businessId={}, customerId={}, serviceId={}, employeeId={}, "
                        + "startAt={}",
                business.getId(), state.getCustomerId(), state.getPendingServiceId(), state.getPendingEmployeeId(),
                state.getPendingStartAt());

        state.setStage(ConversationStage.AWAITING_CONFIRMATION);
        return DispatchOutcome.reply(replyFormatter.confirmationQuestion(business, service.get(), employee.get(),
                state.getPendingStartAt(), unitsOf(state)));
    }

    // ---------------------------------------------------------------------------------------
    // Cantidad de horas en alquiler de espacios
    // ---------------------------------------------------------------------------------------

    /** Máximo de horas (o bloques del tipo de espacio) seguidas; ver app.rental.max-units. */
    @Value("${app.rental.max-units:6}")
    private int maxRentalUnits = 6;

    private static final Map<String, Integer> NUMBER_WORDS = Map.ofEntries(
            Map.entry("un", 1), Map.entry("una", 1), Map.entry("uno", 1), Map.entry("dos", 2),
            Map.entry("tres", 3), Map.entry("cuatro", 4), Map.entry("cinco", 5), Map.entry("seis", 6),
            Map.entry("siete", 7), Map.entry("ocho", 8), Map.entry("nueve", 9), Map.entry("diez", 10),
            Map.entry("once", 11), Map.entry("doce", 12));
    private static final String AMOUNT = "(\\d{1,2}|un|una|uno|dos|tres|cuatro|cinco|seis|siete|ocho|nueve|diez|once|doce)";
    /** "3 horas", "por 2 horas", "mejor una hora", "durante dos horas". Exige la palabra "hora(s)". */
    private static final Pattern UNITS_PHRASE = Pattern.compile(
            "(?iu)^\\s*(?:(?:mejor|por|durante|son|que\\s+sean?|quiero|serian?|serían?)\\s+)*" + AMOUNT
                    + "\\s+horas?\\s*[.!]?\\s*$");
    /** Solo un número ("3"), aceptado únicamente cuando el bot acaba de preguntar la cantidad. */
    private static final Pattern BARE_AMOUNT = Pattern.compile("(?iu)^\\s*" + AMOUNT + "\\s*[.!]?\\s*$");

    private static int unitsOf(ConversationState state) {
        return state.getPendingUnits() != null ? state.getPendingUnits() : 1;
    }

    /**
     * Interpreta la cantidad de horas de un mensaje en alquiler de espacios. Un número solo vale
     * únicamente si el bot está esperando esa respuesta: en otra etapa "3" puede ser una opción o una hora.
     */
    private Optional<Integer> unitsFromMessage(Business business, ConversationState state, String message) {
        if (!business.isSpaceRental() || message == null) {
            return Optional.empty();
        }
        Matcher phrase = UNITS_PHRASE.matcher(message);
        if (phrase.matches()) {
            return Optional.of(amountOf(phrase.group(1)));
        }
        boolean awaitingUnits = state.hasPendingService() && state.getPendingStartAt() != null
                && state.getPendingUnits() == null;
        Matcher bare = BARE_AMOUNT.matcher(message);
        return awaitingUnits && bare.matches() ? Optional.of(amountOf(bare.group(1))) : Optional.empty();
    }

    private static int amountOf(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return NUMBER_WORDS.getOrDefault(lower, lower.chars().allMatch(Character::isDigit) ? Integer.parseInt(lower) : 0);
    }

    /** Guarda la cantidad pedida si es válida; devuelve el mensaje de error si no lo es. */
    private String applyUnits(ConversationState state, int units) {
        if (units < 1 || units > maxRentalUnits) {
            return replyFormatter.invalidUnits(maxRentalUnits);
        }
        state.setPendingUnits(units);
        return null;
    }

    /** Aplica la cantidad de horas del mensaje y avanza el flujo; vacío si el mensaje no la trae. */
    private Optional<DispatchOutcome> applyUnitsFromMessage(Business business, ConversationState state,
                                                            String message) {
        return unitsFromMessage(business, state, message).map(units -> {
            String error = applyUnits(state, units);
            return error != null ? DispatchOutcome.reply(error) : advanceBookingFlow(business, state);
        });
    }

    /** Fin del tramo pedido: inicio más la duración del tipo de espacio por la cantidad de horas. */
    private ZonedDateTime rangeEnd(Business business, ConversationState state) {
        int minutes = serviceRepository.findByIdAndBusinessIdAndActiveTrue(state.getPendingServiceId(), business.getId())
                .map(Service::getDurationMinutes).orElse(60);
        return state.getPendingStartAt().plus((long) minutes * unitsOf(state), java.time.temporal.ChronoUnit.MINUTES)
                .atZone(ZoneId.of(business.getTimezone()));
    }

    /**
     * Consulta de disponibilidad; con una sola unidad usa la variante de siempre (la misma que usan los
     * turnos), con varias exige que todo el tramo esté libre.
     */
    private boolean isFree(Business business, Long employeeId, Long serviceId, Instant startAt, int units) {
        return units > 1
                ? appointmentService.isAvailable(business.getId(), employeeId, serviceId, startAt, units)
                : appointmentService.isAvailable(business.getId(), employeeId, serviceId, startAt);
    }

    private AvailabilityCheck availability(Business business, Long employeeId, Long serviceId, Instant startAt,
                                           int units) {
        return units > 1
                ? appointmentService.checkAvailability(business.getId(), employeeId, serviceId, startAt, units)
                : appointmentService.checkAvailability(business.getId(), employeeId, serviceId, startAt);
    }

    /**
     * Resuelve el profesional contra disponibilidad real (misma fuente de verdad que la
     * revalidación final: {@link AppointmentService#isAvailable}) para el servicio y horario ya
     * conocidos — nunca solo por capacidad de realizar el servicio. Prioridad: un profesional ya
     * elegido (explícito, por pronombre, o de un turno anterior) NUNCA se reemplaza en silencio;
     * si ya no está libre a la hora resuelta, se avisa y se vuelve a pedir horario en lugar de
     * autoasignar otro. Devuelve {@code null} cuando el empleado queda resuelto y se puede
     * continuar.
     */
    private DispatchOutcome resolveEmployeeForProposal(Business business, ConversationState state) {
        if (state.hasPendingEmployee()) {
            Optional<Employee> chosen = employeeRepository.findByIdAndBusinessIdAndActiveTrue(
                    state.getPendingEmployeeId(), business.getId());
            if (chosen.isPresent()) {
                boolean available = isFree(business, chosen.get().getId(),
                        state.getPendingServiceId(), state.getPendingStartAt(), unitsOf(state));
                if (available) {
                    return null;
                }
                if (business.isSpaceRental()) {
                    // Alquiler: el espacio es una preferencia, no un requisito. Si ese no está libre se
                    // asigna otro del mismo tipo; la propuesta muestra cuál, y el cliente puede rechazarla.
                    state.setPendingEmployeeId(null);
                    return assignFreeEmployee(business, state);
                }
                // isAvailable ya confirmó que no puede reservarse; una segunda consulta (misma
                // fuente de verdad, checkAvailability) trae el motivo exacto para no colapsar
                // "ocupado"/"fuera de horario"/"no realiza el servicio" en un único mensaje genérico.
                AvailabilityReason reason = availability(business, chosen.get().getId(),
                        state.getPendingServiceId(), state.getPendingStartAt(), unitsOf(state)).reason();
                String reply = describeUnavailability(business, chosen.get(), state.getPendingServiceId(),
                        reason, state.getPendingStartAt());
                clearTimeKeepingDate(state, business);
                if (reason == AvailabilityReason.EMPLOYEE_CANNOT_PERFORM_SERVICE) {
                    // Un profesional explícito que no realiza el servicio no puede quedar "pegado":
                    // hay que volver a resolverlo (o preguntar) para el nuevo intento.
                    state.setPendingEmployeeId(null);
                }
                return DispatchOutcome.reply(reply);
            }
            // El empleado guardado ya no existe/está activo: se resuelve de nuevo abajo.
            state.setPendingEmployeeId(null);
        }
        return assignFreeEmployee(business, state);
    }

    /**
     * Elige entre los recursos libres para el servicio y horario del borrador. En alquiler de
     * espacios se asigna el primero libre (orden estable por nombre) sin preguntar; en turnos, si hay
     * varios profesionales libres, el cliente elige. {@code null} cuando quedó asignado.
     */
    private DispatchOutcome assignFreeEmployee(Business business, ConversationState state) {
        List<Employee> available = resolveAvailableEmployees(business, state.getPendingServiceId(),
                state.getPendingStartAt(), unitsOf(state));
        if (available.isEmpty()) {
            ZonedDateTime localStart = state.getPendingStartAt().atZone(ZoneId.of(business.getTimezone()));
            String reply = unitsOf(state) > 1
                    ? replyFormatter.noAvailabilityForRange(localStart, rangeEnd(business, state))
                    : replyFormatter.noAvailabilityAt(localStart);
            clearTimeKeepingDate(state, business);
            return DispatchOutcome.reply(reply);
        }
        if (available.size() > 1 && business.isSpaceRental()) {
            Employee first = available.stream().min(stableEmployeeOrder()).orElseThrow();
            state.setPendingEmployeeId(first.getId());
            rememberEmployee(state, first);
            return null;
        }
        if (available.size() > 1) {
            return DispatchOutcome.reply(replyFormatter.multipleEmployeesReply(business, available,
                    state.getPendingStartAt()));
        }

        Employee onlyCandidate = available.get(0);
        state.setPendingEmployeeId(onlyCandidate.getId());
        rememberEmployee(state, onlyCandidate);
        return null;
    }

    /**
     * Descarta solo el horario propuesto y conserva la fecha (la local de {@code pendingStartAt} en
     * la zona del negocio, o la {@code pendingDate} que ya hubiera), para que el cliente pueda
     * responder únicamente con otra hora.
     */
    private void clearTimeKeepingDate(ConversationState state, Business business) {
        if (state.getPendingStartAt() != null) {
            state.setPendingDate(state.getPendingStartAt().atZone(ZoneId.of(business.getTimezone())).toLocalDate());
        }
        state.setPendingStartAt(null);
    }

    /**
     * Mensaje que es solo una hora ("18hs", "18", "a las 18"...) contra la fecha ya conocida del
     * borrador. Vacío si no hay fecha en contexto o el mensaje no es una hora (sigue el flujo normal);
     * nunca asume "hoy".
     */
    private Optional<DispatchOutcome> applyBareTime(Business business, ConversationState state, String message) {
        LocalDate knownDate = knownContextDate(state, business);
        if (knownDate == null) {
            return Optional.empty();
        }
        String text = businessDateTimeResolver.mentionsSameDay(message)
                ? businessDateTimeResolver.stripTimeContext(message)
                : message;
        try {
            Optional<Instant> resolved = businessDateTimeResolver.resolveBareTime(text, knownDate,
                    business.getTimezone());
            if (resolved.isEmpty()) {
                return Optional.empty();
            }
            state.setPendingStartAt(resolved.get());
            state.setPendingDate(null);
            return Optional.of(advanceBookingFlow(business, state));
        } catch (AmbiguousTimeException ambiguous) {
            discardProposedTime(state, business);
            return Optional.of(DispatchOutcome.reply(ambiguous.getMessage()));
        } catch (BusinessException invalid) {
            discardProposedTime(state, business);
            return Optional.of(DispatchOutcome.reply(INVALID_TIME_REPLY));
        }
    }

    /** Si había un horario propuesto, lo anula (conservando la fecha) porque el cliente quiso cambiarlo. */
    private void discardProposedTime(ConversationState state, Business business) {
        if (state.getPendingStartAt() != null) {
            clearTimeKeepingDate(state, business);
            state.setStage(ConversationStage.COLLECTING);
        }
    }

    /**
     * Redacta el motivo específico por el que un profesional puntual no está disponible. {@code
     * reason} puede llegar {@code null} en la ventana (extremadamente improbable) entre la consulta
     * boolean y la de motivo detallado; se trata igual que OVERLAPPING (el motivo más común) para
     * no romper el flujo con un mensaje vacío.
     */
    private String describeUnavailability(Business business, Employee employee, Long serviceId,
                                           AvailabilityReason reason, Instant startAt) {
        Service service = serviceId != null
                ? serviceRepository.findByIdAndBusinessIdAndActiveTrue(serviceId, business.getId()).orElse(null)
                : null;
        ZonedDateTime localStart = startAt.atZone(ZoneId.of(business.getTimezone()));
        AvailabilityReason resolvedReason = reason != null ? reason : AvailabilityReason.OVERLAPPING;
        return replyFormatter.formatUnavailableReason(business, employee, service, resolvedReason, localStart);
    }

    /** Empleados activos, habilitados para el servicio, y realmente libres en ese horario. */
    private List<Employee> resolveAvailableEmployees(Business business, Long serviceId, Instant startAt) {
        return resolveAvailableEmployees(business, serviceId, startAt, 1);
    }

    private List<Employee> resolveAvailableEmployees(Business business, Long serviceId, Instant startAt, int units) {
        List<Employee> candidates = employeesForService(business.getId(), serviceId);
        if (candidates.isEmpty()) {
            return candidates;
        }
        return candidates.stream()
                .filter(employee -> isFree(business, employee.getId(), serviceId, startAt, units))
                .toList();
    }

    /**
     * Recuerda el último Employee mencionado o resuelto en la conversación, para poder resolver
     * referencias pronominales ("con él", "el mismo") sin volver a preguntar el profesional.
     */
    private void rememberEmployee(ConversationState state, Employee employee) {
        state.setLastReferencedEmployeeId(employee.getId());
        state.setLastReferencedEmployeeName(replyFormatter.employeeDisplayName(employee));
    }

    private boolean referencesLastEmployee(String rawMessage) {
        return rawMessage != null && EMPLOYEE_PRONOUN_REFERENCE.matcher(rawMessage).find();
    }

    private List<Employee> employeesForService(Long businessId, Long serviceId) {
        return activeEmployees(businessId).stream()
                .filter(employee -> employee.getServices().stream()
                        .anyMatch(assigned -> assigned.getId().equals(serviceId)))
                .toList();
    }

    private List<Employee> activeEmployees(Long businessId) {
        return employeeRepository.findByBusinessIdAndFirstNameContainingIgnoreCaseAndActiveTrue(
                        businessId, "", Pageable.unpaged())
                .getContent();
    }

    private boolean employeeCanPerformService(Long businessId, Long employeeId, Long serviceId) {
        return employeeRepository.findByIdAndBusinessIdAndActiveTrue(employeeId, businessId)
                .map(employee -> employee.getServices().stream()
                        .anyMatch(assigned -> assigned.getId().equals(serviceId)))
                .orElse(false);
    }

    /**
     * Aplica sobre el borrador persistido (ConversationState) los datos que la IA extrajo de
     * este turno, sin pisar nunca un dato ya confirmado por uno ausente (NONE). Devuelve un
     * mensaje de error si algo mencionado explícitamente no pudo resolverse contra el negocio
     * real (servicio inexistente, empleado inexistente, fecha/hora inválida).
     */
    private String mergeParsedIntoDraft(ConversationState state, Business business, ParsedAiReply parsed,
                                         String rawMessage) {
        // Un nombre que coincide con varios se pregunta al final: el resto de los datos del mensaje
        // (fecha y hora) se aplica igual para no volver a pedirlos.
        String ambiguity = null;

        List<Service> services = parsed.serviceName() != null
                ? findServicesByName(business.getId(), parsed.serviceName())
                : List.of();
        if (parsed.serviceName() != null && services.isEmpty()) {
            return serviceNotFoundReply(business.getId());
        }
        if (services.size() > 1) {
            state.setPendingServiceId(null);
            state.offerServices(services.stream().map(Service::getId).toList());
            ambiguity = replyFormatter.ambiguousServiceList(business, services);
        } else if (services.size() == 1) {
            Long newServiceId = services.get(0).getId();
            boolean serviceActuallyChanged = !newServiceId.equals(state.getPendingServiceId());
            state.setPendingServiceId(newServiceId);
            // Un profesional ya elegido (explícito, por pronombre, o de un turno anterior) NUNCA
            // se pisa solo porque el mensaje repite/reafirma el servicio. Solo se limpia si el
            // servicio realmente cambió Y el profesional ya elegido no puede realizar el nuevo
            // servicio.
            if (serviceActuallyChanged && state.hasPendingEmployee()
                    && !employeeCanPerformService(business.getId(), state.getPendingEmployeeId(), newServiceId)) {
                state.setPendingEmployeeId(null);
            }
        }

        if (parsed.employeeName() != null) {
            List<Employee> employees = narrowDownEmployees(state,
                    findEmployeesByName(business.getId(), parsed.employeeName()));
            if (employees.isEmpty()) {
                return employeeNotFoundReply(business, state.getPendingServiceId());
            }
            if (employees.size() > 1) {
                state.setPendingEmployeeId(null);
                if (ambiguity == null) {
                    ambiguity = replyFormatter.ambiguousEmployees(business, employees);
                }
            } else {
                state.setPendingEmployeeId(employees.get(0).getId());
                rememberEmployee(state, employees.get(0));
            }
        } else if (!state.hasPendingEmployee() && state.getLastReferencedEmployeeId() != null
                && referencesLastEmployee(rawMessage)) {
            // "con él"/"el mismo"/etc.: el usuario se refiere al último profesional mencionado,
            // no a uno nuevo. No hace falta volver a preguntar el nombre.
            state.setPendingEmployeeId(state.getLastReferencedEmployeeId());
        }

        if (business.isSpaceRental() && parsed.hours() != null) {
            String unitsIssue = applyUnits(state, parsed.hours());
            if (unitsIssue != null) {
                return unitsIssue;
            }
        }

        if (parsed.startAtText() != null) {
            String timeIssue = resolveAndMergeStartAt(state, business, parsed.startAtText());
            if (timeIssue != null) {
                return timeIssue;
            }
        }

        return ambiguity;
    }

    /**
     * Entre varios profesionales con el nombre indicado, prefiere el que ya estaba elegido y después
     * el único que realiza el servicio. Si se llaman exactamente igual no hay forma de preguntar cuál,
     * y se toma el primero.
     */
    private List<Employee> narrowDownEmployees(ConversationState state, List<Employee> matches) {
        if (matches.size() < 2) {
            return matches;
        }
        Optional<Employee> alreadyChosen = matches.stream()
                .filter(employee -> employee.getId().equals(state.getPendingEmployeeId()))
                .findFirst();
        if (alreadyChosen.isPresent()) {
            return List.of(alreadyChosen.get());
        }
        List<Employee> candidates = matches;
        if (state.hasPendingService()) {
            List<Employee> qualified = matches.stream()
                    .filter(employee -> employee.getServices().stream()
                            .anyMatch(service -> service.getId().equals(state.getPendingServiceId())))
                    .toList();
            if (!qualified.isEmpty()) {
                candidates = qualified;
            }
        }
        long distinctNames = candidates.stream()
                .map(employee -> normalizeForNameMatch(replyFormatter.employeeDisplayName(employee)))
                .distinct()
                .count();
        return distinctNames == 1 ? List.of(candidates.get(0)) : candidates;
    }

    private String serviceNotFoundReply(Long businessId) {
        return activeServices(businessId).stream()
                .findFirst()
                .map(service -> ConversationReplyFormatter.withExample(SERVICE_NOT_FOUND_REPLY,
                        "\"" + service.getName() + "\""))
                .orElse(SERVICE_NOT_FOUND_REPLY);
    }

    private String employeeNotFoundReply(Business business, Long serviceId) {
        boolean rental = business.isSpaceRental();
        String reply = rental ? SPACE_NOT_FOUND_REPLY : EMPLOYEE_NOT_FOUND_REPLY;
        List<Employee> candidates = serviceId != null
                ? employeesForService(business.getId(), serviceId)
                : activeEmployees(business.getId());
        return candidates.stream()
                .min(stableEmployeeOrder())
                .map(employee -> ConversationReplyFormatter.withExample(reply,
                        "\"" + (rental ? "" : "con ") + replyFormatter.employeeDisplayName(employee) + "\""))
                .orElse(reply);
    }

    /** Orden fijo de los recursos (por nombre, luego id): la base no garantiza ninguno. */
    private Comparator<Employee> stableEmployeeOrder() {
        return Comparator.comparing((Employee employee) -> normalizeForNameMatch(replyFormatter.employeeDisplayName(employee)))
                .thenComparing(Employee::getId);
    }

    /** Entero solo (opcionalmente con "." o ")" final), p. ej. "2", "2.", "2)". */
    private static final Pattern SERVICE_OPTION_NUMBER = Pattern.compile("^\\s*(\\d{1,6})\\s*[.)]?\\s*$");
    private static final Pattern SERVICE_MATCH_VERB_LEAD_IN = Pattern.compile(
            "(?i)^(?:quiero|prefiero|quisiera|dame)\\s+");
    private static final Pattern SERVICE_MATCH_ARTICLE_LEAD_IN = Pattern.compile("(?i)^(?:el|la)\\s+");

    /**
     * Resuelve el mensaje del cliente directamente contra los Services activos, sin pasar por la
     * IA. Se consulta en {@code respondCollecting} ANTES de clasificar con el modelo — no como
     * respaldo posterior — porque una respuesta corta y sin verbo ("Corte premium") puede ser
     * reclasificada por la IA como {@code LIST_SERVICES} (no solo como {@code BOOK_APPOINTMENT}
     * sin SERVICE_NAME), y esa rama corta el flujo antes de llegar a cualquier fusión de datos. Al
     * resolver el match determinístico primero, el resultado deja de depender de qué intent le
     * asigne el modelo a un mensaje ambiguo. Match exacto/normalizado únicamente (mayúsculas,
     * acentos, espacios externos y un prefijo simple de verbo/artículo) — nunca fuzzy matching. Si
     * el mensaje normalizado coincide con más de un servicio activo, no arriesga una elección
     * ambigua: devuelve vacío y el flujo sigue su curso normal (clasificación por IA).
     */
    private Optional<Service> matchSingleActiveService(Long businessId, String rawMessage) {
        if (rawMessage == null) {
            return Optional.empty();
        }
        String normalizedMessage = normalizeForServiceMatch(rawMessage);
        if (normalizedMessage.isEmpty()) {
            return Optional.empty();
        }
        List<Service> matches = activeServices(businessId).stream()
                .filter(candidate -> normalizedMessage.equals(normalizeForServiceMatch(candidate.getName())))
                .toList();
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    private String normalizeForServiceMatch(String value) {
        String lower = value.trim().toLowerCase(Locale.ROOT);
        String withoutAccents = java.text.Normalizer.normalize(lower, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "");
        String withoutVerbLeadIn = SERVICE_MATCH_VERB_LEAD_IN.matcher(withoutAccents).replaceFirst("");
        String withoutArticleLeadIn = SERVICE_MATCH_ARTICLE_LEAD_IN.matcher(withoutVerbLeadIn).replaceFirst("");
        return withoutArticleLeadIn.replaceAll("\\s+", " ").trim();
    }

    private String resolveAndMergeStartAt(ConversationState state, Business business, String startAtText) {
        String trimmed = startAtText.trim();
        LocalDate knownDate = knownContextDate(state, business);
        String timeText = businessDateTimeResolver.stripTimeContext(trimmed);
        boolean canUseKnownDate = knownDate != null && businessDateTimeResolver.isContextTime(timeText);

        try {
            Instant resolved = canUseKnownDate
                    ? businessDateTimeResolver.resolveInContext(timeText, knownDate, business.getTimezone())
                    : businessDateTimeResolver.resolve(trimmed, business.getTimezone());
            state.setPendingStartAt(resolved);
            state.setPendingDate(null);
            return null;
        } catch (UnresolvedTimeException unresolved) {
            // Se conserva la fecha para que alcance con responder la hora.
            state.setPendingDate(unresolved.getResolvedDate());
            state.setPendingStartAt(null);
            return unresolved.getMessage();
        } catch (MissingTimeException missingTime) {
            if (state.getPendingStartAt() != null) {
                // Solo cambió el día: se conserva la hora que el cliente ya había elegido.
                state.setPendingStartAt(atSameTime(missingTime.getResolvedDate(), state.getPendingStartAt(), business));
                state.setPendingDate(null);
                return null;
            }
            state.setPendingDate(missingTime.getResolvedDate());
            state.setPendingStartAt(null);
            return null;
        } catch (BusinessException ex) {
            return ex.getMessage() != null ? ex.getMessage() : BOOKING_FAILED_REPLY;
        }
    }

    /** El día indicado, a la misma hora local que {@code timeSource}. */
    private Instant atSameTime(LocalDate date, Instant timeSource, Business business) {
        ZoneId zone = ZoneId.of(business.getTimezone());
        return date.atTime(timeSource.atZone(zone).toLocalTime()).atZone(zone).toInstant();
    }

    /**
     * Fecha ya conocida de un turno anterior contra la cual combinar una hora "pelada" (sin
     * fecha) de este turno: o bien una fecha resuelta pero sin hora todavía
     * ({@link ConversationState#getPendingDate()}), o bien la fecha de una propuesta ya completa
     * que el cliente está corrigiendo (ej. "mejor a las 17" durante la confirmación).
     */
    private LocalDate knownContextDate(ConversationState state, Business business) {
        if (state.getPendingDate() != null) {
            return state.getPendingDate();
        }
        if (state.getPendingStartAt() != null) {
            return state.getPendingStartAt().atZone(ZoneId.of(business.getTimezone())).toLocalDate();
        }
        return null;
    }

    // ---------------------------------------------------------------------------------------
    // Disponibilidad puntual (distinto de reservar): respuesta breve, sin crear ningún draft
    // ---------------------------------------------------------------------------------------

    /**
     * Consulta disponibilidad usando el borrador consolidado, no solo lo que la IA extrajo de
     * este mensaje puntual: "¿Está disponible?" (sin repetir servicio/profesional/horario) debe
     * resolverse con los datos ya conocidos de la conversación, no volver a pedirlos ni quedarse
     * en una promesa ("déjame verificar") sin ejecutar la consulta real. serviceId es opcional:
     * {@link AppointmentService#isAvailable} tolera consultarlo sin servicio conocido (ej. "¿Juan
     * está libre a las 4?" antes de que el cliente mencione qué quiere hacerse).
     */
    private ConversationResponse handleCheckAvailability(Business business, ConversationState state,
                                                           ParsedAiReply parsed, String rawMessage) {
        String mergeFailure = mergeParsedIntoDraft(state, business, parsed, rawMessage);
        if (mergeFailure != null) {
            return finish(state, business, mergeFailure, ConversationIntent.CHECK_AVAILABILITY,
                    parsed.confidence(), null);
        }

        // Consulta genérica ("¿qué horarios tienen disponibles?", "¿para cuándo tienen lugar?"):
        // el servicio ya se conoce pero todavía no hay un horario puntual que validar. En vez de
        // caer en el texto libre de la IA (que solo tiene el Schedule bruto como contexto, nunca
        // Appointments existentes: ver AJUSTE 1/2/3), se arma una lista real de horarios libres.
        if (state.getPendingStartAt() == null && state.hasPendingService()) {
            return respondWithAvailabilityList(business, state, parsed);
        }

        if (state.getPendingStartAt() != null && !state.hasPendingEmployee() && state.hasPendingService()) {
            List<Employee> available = resolveAvailableEmployees(business, state.getPendingServiceId(),
                    state.getPendingStartAt(), unitsOf(state));
            if (available.size() == 1) {
                state.setPendingEmployeeId(available.get(0).getId());
                rememberEmployee(state, available.get(0));
            }
        }

        Optional<Employee> employee = state.hasPendingEmployee()
                ? employeeRepository.findByIdAndBusinessIdAndActiveTrue(state.getPendingEmployeeId(), business.getId())
                : Optional.empty();

        if (employee.isEmpty() || state.getPendingStartAt() == null) {
            return finish(state, business, parsed.reply(), ConversationIntent.CHECK_AVAILABILITY,
                    parsed.confidence(), null);
        }
        rememberEmployee(state, employee.get());

        Long serviceId = state.hasPendingService() ? state.getPendingServiceId() : null;
        String serviceName = state.hasPendingService()
                ? serviceRepository.findByIdAndBusinessIdAndActiveTrue(state.getPendingServiceId(), business.getId())
                        .map(Service::getName).orElse(null)
                : null;

        boolean available = isFree(business, employee.get().getId(), serviceId,
                state.getPendingStartAt(), unitsOf(state));
        ZonedDateTime localStart = state.getPendingStartAt().atZone(ZoneId.of(business.getTimezone()));
        String reply = replyFormatter.availabilityAnswer(business, employee.get(), available, localStart, serviceName);

        return finish(state, business, reply, ConversationIntent.CHECK_AVAILABILITY, parsed.confidence(), null);
    }

    /**
     * Arma una lista de horarios REALMENTE libres (Schedule menos Appointments existentes,
     * respetando la duración real del Service) para el servicio ya conocido del borrador. Nunca
     * delega esta cuenta a la IA ni a un volcado del Schedule: cada candidato pasa por {@link
     * AppointmentService#findAvailableSlots}, la misma fuente de verdad que valida la reserva
     * final. Si el cliente ya mencionó un profesional explícito, la lista se acota a ese único
     * profesional (no se le ofrecen horarios de otro sin que lo haya pedido); si no, se listan
     * todos los que realizan el servicio. Si ya hay una fecha conocida (el cliente dijo "el
     * jueves" pero no la hora), se busca solo ese día; si no hay fecha, se recorren los próximos
     * días hasta juntar un puñado de opciones por profesional.
     */
    private ConversationResponse respondWithAvailabilityList(Business business, ConversationState state,
                                                               ParsedAiReply parsed) {
        Optional<Service> service = serviceRepository.findByIdAndBusinessIdAndActiveTrue(
                state.getPendingServiceId(), business.getId());
        if (service.isEmpty()) {
            return finish(state, business, serviceNotFoundReply(business.getId()),
                    ConversationIntent.CHECK_AVAILABILITY,
                    parsed.confidence(), null);
        }

        List<Employee> candidates = state.hasPendingEmployee()
                ? employeeRepository.findByIdAndBusinessIdAndActiveTrue(state.getPendingEmployeeId(), business.getId())
                        .map(List::of).orElse(List.of())
                : employeesForService(business.getId(), state.getPendingServiceId());

        boolean singleDayOnly = state.getPendingDate() != null;
        LocalDate startDate = singleDayOnly
                ? state.getPendingDate()
                : ZonedDateTime.now(ZoneId.of(business.getTimezone())).toLocalDate();

        // Un solo día se pide completo (tope = máximo de arranques posibles en un día), así que nunca
        // se corta en silencio. Sin fecha se recorren varios días con un tope menor: si se alcanza,
        // el formateador avisa que puede haber más en vez de presentar la lista como completa.
        int queryLimit = singleDayOnly ? MAX_AVAILABILITY_SLOTS_PER_DAY : MAX_AVAILABILITY_SLOTS_PER_EMPLOYEE;
        Map<Employee, List<Instant>> slotsByEmployee = new LinkedHashMap<>();
        for (Employee employee : candidates) {
            List<Instant> slots = singleDayOnly
                    ? appointmentService.findAvailableSlots(business.getId(), employee.getId(),
                            state.getPendingServiceId(), startDate, queryLimit)
                    : collectUpcomingSlots(business, employee, state.getPendingServiceId(), startDate);
            slotsByEmployee.put(employee, slots);
        }

        String reply;
        if (business.isSpaceRental() && candidates.size() > 1) {
            // Alquiler: al cliente le importa el horario, no qué espacio. Se muestra cada horario en el
            // que haya al menos un lugar libre; el espacio se asigna al confirmar.
            List<Instant> anyFree = slotsByEmployee.values().stream().flatMap(List::stream)
                    .distinct().sorted().toList();
            boolean partial = slotsByEmployee.values().stream().anyMatch(slots -> slots.size() >= queryLimit);
            reply = replyFormatter.formatAvailabilityList(business, service.get(), anyFree,
                    partial ? anyFree.size() : Integer.MAX_VALUE);
        } else if (candidates.size() <= 1) {
            reply = replyFormatter.formatAvailabilityList(business, service.get(),
                    slotsByEmployee.values().stream().findFirst().orElse(List.of()), queryLimit);
        } else {
            reply = replyFormatter.formatEmployeeAvailability(business, service.get(), slotsByEmployee, queryLimit);
        }

        return finish(state, business, reply, ConversationIntent.CHECK_AVAILABILITY, parsed.confidence(), null);
    }

    /** Recorre los próximos días (hasta MAX_AVAILABILITY_DAYS_LOOKAHEAD) juntando horarios reales hasta el tope. */
    private List<Instant> collectUpcomingSlots(Business business, Employee employee, Long serviceId, LocalDate fromDate) {
        List<Instant> slots = new ArrayList<>();
        LocalDate date = fromDate;
        for (int day = 0; day < MAX_AVAILABILITY_DAYS_LOOKAHEAD && slots.size() < MAX_AVAILABILITY_SLOTS_PER_EMPLOYEE; day++) {
            List<Instant> daySlots = appointmentService.findAvailableSlots(business.getId(), employee.getId(),
                    serviceId, date, MAX_AVAILABILITY_SLOTS_PER_EMPLOYEE - slots.size());
            slots.addAll(daySlots);
            date = date.plusDays(1);
        }
        return slots;
    }

    // ---------------------------------------------------------------------------------------
    // Cancelar / reprogramar una cita existente. Reglas de seguridad (GS-BOT-002):
    //  - La identidad del cliente es SOLO el teléfono remitente del webhook (Customer resuelto en
    //    route()); el APPOINTMENT_ID / nombre / teléfono que extraiga la IA se ignora por completo.
    //  - Nunca se ejecuta por la sola intención: se identifica una cita PROPIA, se muestra, y se
    //    exige un sí inequívoco (ConfirmationClassifier#isSimpleAffirmation) antes de escribir.
    //  - Propiedad, estado y disponibilidad se revalidan en AppointmentService al ejecutar.
    //  - La respuesta de éxito se redacta con el AppointmentResponse efectivamente persistido,
    //    jamás con el REPLY de la IA.
    //  - El estado vive en campos pending_operation_* y en etapas propias, separado del borrador
    //    de reserva nueva.
    // ---------------------------------------------------------------------------------------

    private static final int MAX_APPOINTMENT_OPTIONS = 5;
    private static final String NO_UPCOMING_APPOINTMENT_REPLY =
            "No encontré ninguna reserva futura para modificar.";
    private static final String OPERATION_DISCARDED_REPLY = ConversationReplyFormatter.withExample(
            "Sin problema, no hice ningún cambio en tu reserva. ¿En qué más puedo ayudarte?", MENU_EXAMPLE);
    private static final String APPOINTMENT_NOT_MODIFIABLE_REPLY =
            "Esa reserva ya no se puede modificar. No hice ningún cambio.";
    private static final String OPERATION_FAILED_REPLY =
            "No pude completar el cambio en este momento. Probá de nuevo en unos minutos.";
    private static final String ASK_NEW_TIME_AGAIN_REPLY =
            "¿Para cuándo querés moverla? Decime día y hora, por ejemplo \"mañana a las 15\", o \"no\" para dejarla como está.";
    private static final String ASK_NEW_HOUR_REPLY = ConversationReplyFormatter.withExample(
            "¿A qué hora te gustaría?", TIME_EXAMPLE);
    private static final String RESCHEDULE_SLOT_TAKEN_REPLY = ConversationReplyFormatter.withExample(
            "Ese horario acaba de dejar de estar disponible. ¿Qué otro horario preferís?", "\"mañana a las 15\"");

    private ConversationIntent intentOf(PendingOperation operation) {
        return operation == PendingOperation.RESCHEDULE
                ? ConversationIntent.RESCHEDULE_APPOINTMENT
                : ConversationIntent.CANCEL_APPOINTMENT;
    }

    /** Punto de entrada desde la intención de la IA: solo INICIA el flujo, nunca modifica una cita. */
    private ConversationResponse startAppointmentOperation(Business business, ConversationState state,
                                                           Customer customer, ParsedAiReply parsed) {
        PendingOperation operation = parsed.intent() == ConversationIntent.RESCHEDULE_APPOINTMENT
                ? PendingOperation.RESCHEDULE
                : PendingOperation.CANCEL;
        return startAppointmentOperation(business, state, customer, operation, parsed.startAtText());
    }

    /** Inicia cancelación/reprogramación (desde la IA o desde el menú); misma lógica segura en ambos casos. */
    private ConversationResponse startAppointmentOperation(Business business, ConversationState state,
                                                           Customer customer, PendingOperation operation,
                                                           String startAtHint) {
        state.clearPendingOperation();
        state.setPendingOperation(operation);
        if (operation == PendingOperation.RESCHEDULE && startAtHint != null) {
            // Solo una pista: se valida recién cuando haya una cita propia identificada. Si no
            // se pudo interpretar, más adelante se vuelve a preguntar. Una hora sin fecha solo se
            // puede aplicar si hay una única cita posible, de la que se toma el día.
            List<AppointmentResponse> upcoming = appointmentService.findUpcomingForCustomer(
                    business.getId(), customer.getId(), MAX_APPOINTMENT_OPTIONS);
            applyOperationStart(state, business, startAtHint, startAtHint,
                    upcoming.size() == 1 ? upcoming.get(0) : null);
        }
        return presentOwnAppointments(business, state, customer, null);
    }

    /** Lista las citas futuras PROPIAS y avanza según haya 0, 1 o varias. */
    private ConversationResponse presentOwnAppointments(Business business, ConversationState state,
                                                        Customer customer, String replyPrefix) {
        PendingOperation operation = state.getPendingOperation();
        List<AppointmentResponse> upcoming = appointmentService.findUpcomingForCustomer(
                business.getId(), customer.getId(), MAX_APPOINTMENT_OPTIONS);
        String prefix = replyPrefix != null ? replyPrefix + "\n\n" : "";

        if (upcoming.isEmpty()) {
            state.clearPendingOperation();
            return finish(state, business, NO_UPCOMING_APPOINTMENT_REPLY, intentOf(operation),
                    DETERMINISTIC_CONFIDENCE, null);
        }
        if (upcoming.size() == 1) {
            return proceedWithAppointment(business, state, customer, upcoming.get(0));
        }
        state.offerPendingOperationOptions(upcoming.stream().map(AppointmentResponse::getId).toList());
        state.setPendingOperationAppointmentId(null);
        state.setStage(ConversationStage.AWAITING_APPOINTMENT_CHOICE);
        String verb = operation == PendingOperation.RESCHEDULE ? "reprogramar" : "cancelar";
        return finish(state, business, prefix + replyFormatter.appointmentChoiceList(business, upcoming, verb),
                intentOf(operation), DETERMINISTIC_CONFIDENCE, null);
    }

    private ConversationResponse proceedWithAppointment(Business business, ConversationState state,
                                                        Customer customer, AppointmentResponse appointment) {
        PendingOperation operation = state.getPendingOperation();
        state.setPendingOperationAppointmentId(appointment.getId());
        state.setPendingOperationOptions(null);

        if (operation == PendingOperation.CANCEL) {
            state.setStage(ConversationStage.AWAITING_CANCEL_CONFIRM);
            return finish(state, business, replyFormatter.cancelQuestion(business, appointment),
                    ConversationIntent.CANCEL_APPOINTMENT, DETERMINISTIC_CONFIDENCE, null);
        }
        if (state.getPendingOperationNewStartAt() != null) {
            return proposeReschedule(business, state, customer, appointment);
        }
        state.setStage(ConversationStage.AWAITING_RESCHEDULE_TIME);
        String ask = state.getPendingOperationNewDate() != null
                ? ASK_NEW_HOUR_REPLY
                : replyFormatter.askNewTime(business, appointment);
        return finish(state, business, ask, ConversationIntent.RESCHEDULE_APPOINTMENT,
                DETERMINISTIC_CONFIDENCE, null);
    }

    private ConversationResponse respondToPendingOperation(Business business, String message, ConversationState state,
                                                           Optional<Customer> customerOpt) {
        if (customerOpt.isEmpty() || !state.hasPendingOperation()) {
            state.clearPendingOperation();
            return finish(state, business, NO_APPOINTMENT_FOUND_REPLY, ConversationIntent.UNKNOWN,
                    DETERMINISTIC_CONFIDENCE, null);
        }
        Customer customer = customerOpt.get();
        return switch (state.getStage()) {
            case AWAITING_APPOINTMENT_CHOICE -> respondToAppointmentChoice(business, message, state, customer);
            case AWAITING_CANCEL_CONFIRM -> respondToCancelConfirmation(business, message, state, customer);
            case AWAITING_RESCHEDULE_TIME -> respondToRescheduleTime(business, message, state, customer);
            case AWAITING_RESCHEDULE_CONFIRM -> respondToRescheduleConfirmation(business, message, state, customer);
            default -> throw new IllegalStateException("Etapa sin operación pendiente: " + state.getStage());
        };
    }

    private ConversationResponse discardOperation(Business business, ConversationState state) {
        ConversationIntent intent = intentOf(state.getPendingOperation());
        state.clearPendingOperation();
        return finish(state, business, OPERATION_DISCARDED_REPLY, intent, DETERMINISTIC_CONFIDENCE, null);
    }

    private ConversationResponse operationNotModifiable(Business business, ConversationState state) {
        ConversationIntent intent = intentOf(state.getPendingOperation());
        state.clearPendingOperation();
        return finish(state, business, APPOINTMENT_NOT_MODIFIABLE_REPLY, intent, DETERMINISTIC_CONFIDENCE, null);
    }

    // --- Elegir entre varias citas ------------------------------------------------------------

    private ConversationResponse respondToAppointmentChoice(Business business, String message,
                                                            ConversationState state, Customer customer) {
        Matcher matcher = SERVICE_OPTION_NUMBER.matcher(message == null ? "" : message);
        if (!matcher.matches()) {
            if (confirmationClassifier.isSimpleNegation(message)) {
                return discardOperation(business, state);
            }
            return presentOwnAppointments(business, state, customer,
                    "Elegí una reserva respondiendo con su número (o \"no\" para dejarlo así).");
        }
        List<Long> options = state.pendingOperationOptionList();
        int option = Integer.parseInt(matcher.group(1));
        if (option < 1 || option > options.size()) {
            return presentOwnAppointments(business, state, customer, "Esa opción no es válida.");
        }
        // Se revalida contra la base: debe seguir siendo del cliente y modificable.
        Optional<AppointmentResponse> chosen = appointmentService.findModifiableForCustomer(
                business.getId(), customer.getId(), options.get(option - 1));
        if (chosen.isEmpty()) {
            return presentOwnAppointments(business, state, customer, "Esa reserva ya no está disponible.");
        }
        return proceedWithAppointment(business, state, customer, chosen.get());
    }

    // --- Cancelación --------------------------------------------------------------------------

    private ConversationResponse respondToCancelConfirmation(Business business, String message,
                                                             ConversationState state, Customer customer) {
        if (confirmationClassifier.isSimpleAffirmation(message)) {
            return executeCancel(business, state, customer);
        }
        if (confirmationClassifier.isSimpleNegation(message)) {
            return discardOperation(business, state);
        }
        // Ambiguo ("sí, pero...", "no, mejor...", cualquier otra cosa): no se ejecuta nada.
        Optional<AppointmentResponse> appointment = appointmentService.findModifiableForCustomer(
                business.getId(), customer.getId(), state.getPendingOperationAppointmentId());
        if (appointment.isEmpty()) {
            return operationNotModifiable(business, state);
        }
        return finish(state, business, "Todavía no cancelé nada. " + replyFormatter.cancelQuestion(
                        business, appointment.get()), ConversationIntent.CANCEL_APPOINTMENT,
                DETERMINISTIC_CONFIDENCE, null);
    }

    private ConversationResponse executeCancel(Business business, ConversationState state, Customer customer) {
        Long appointmentId = state.getPendingOperationAppointmentId();
        try {
            AppointmentResponse cancelled = appointmentService.cancelForCustomer(
                    business.getId(), customer.getId(), appointmentId);
            if (cancelled == null || cancelled.getId() == null || cancelled.getStatus() != AppointmentStatus.CANCELLED) {
                log.warn("cancelForCustomer devolvió un resultado no cancelado. businessId={}", business.getId());
                return operationFailed(business, state);
            }
            log.info("Cita cancelada por el cliente tras confirmación. businessId={}, appointmentId={}",
                    business.getId(), cancelled.getId());
            state.clearPendingOperation();
            return finish(state, business, replyFormatter.cancelDone(business, cancelled),
                    ConversationIntent.CANCEL_APPOINTMENT, CONFIRMED_BOOKING_CONFIDENCE, cancelled.getId());
        } catch (AppointmentNotFoundException | AppointmentNotModifiableException ex) {
            return operationNotModifiable(business, state);
        } catch (RuntimeException ex) {
            log.error("Error al cancelar una cita. businessId={}, exceptionType={}, exceptionMessage={}",
                    business.getId(), ex.getClass().getSimpleName(), ex.getMessage());
            return operationFailed(business, state);
        }
    }

    private ConversationResponse operationFailed(Business business, ConversationState state) {
        ConversationIntent intent = intentOf(state.getPendingOperation());
        state.clearPendingOperation();
        return finish(state, business, OPERATION_FAILED_REPLY, intent, DETERMINISTIC_CONFIDENCE, null);
    }

    // --- Reprogramación -----------------------------------------------------------------------

    private ConversationResponse respondToRescheduleTime(Business business, String message,
                                                         ConversationState state, Customer customer) {
        if (confirmationClassifier.isSimpleNegation(message)) {
            return discardOperation(business, state);
        }
        return applyNewTimeFromMessage(business, message, state, customer);
    }

    /**
     * Horario pedido en el mensaje: si es solo una hora o "el mismo día" se toma tal cual, sin IA; en
     * otro caso se extrae SOLO el START_AT con la IA. {@code null} si el mensaje no trae ninguno.
     */
    private String requestedStartText(Business business, ConversationState state, String message) {
        String timeText = businessDateTimeResolver.stripTimeContext(message);
        boolean direct = businessDateTimeResolver.isContextTime(timeText)
                || (timeText.isEmpty() && businessDateTimeResolver.mentionsSameDay(message));
        return direct ? message : askAi(business, state, message).startAtText();
    }

    private ConversationResponse applyNewTimeFromMessage(Business business, String message,
                                                         ConversationState state, Customer customer) {
        String startText = requestedStartText(business, state, message);
        if (startText == null) {
            return finish(state, business, ASK_NEW_TIME_AGAIN_REPLY, ConversationIntent.RESCHEDULE_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE, null);
        }
        Optional<AppointmentResponse> current = appointmentService.findModifiableForCustomer(
                business.getId(), customer.getId(), state.getPendingOperationAppointmentId());
        if (current.isEmpty()) {
            return operationNotModifiable(business, state);
        }
        String error = applyOperationStart(state, business, startText, message, current.get());
        if (error != null) {
            return finish(state, business, error, ConversationIntent.RESCHEDULE_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE, null);
        }
        if (state.getPendingOperationNewStartAt() == null) {
            state.setStage(ConversationStage.AWAITING_RESCHEDULE_TIME);
            return finish(state, business, ASK_NEW_HOUR_REPLY, ConversationIntent.RESCHEDULE_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE, null);
        }
        return proposeReschedule(business, state, customer, current.get());
    }

    /** Comprueba disponibilidad real del nuevo horario y, si está libre, pide confirmación. */
    private ConversationResponse proposeReschedule(Business business, ConversationState state,
                                                   Customer customer, AppointmentResponse appointment) {
        Instant newStart = state.getPendingOperationNewStartAt();
        AvailabilityCheck check;
        try {
            check = appointmentService.checkRescheduleForCustomer(
                    business.getId(), customer.getId(), appointment.getId(), newStart);
        } catch (AppointmentNotFoundException | AppointmentNotModifiableException ex) {
            return operationNotModifiable(business, state);
        }
        if (!check.available()) {
            AvailabilityReason reason = check.reason() != null ? check.reason() : AvailabilityReason.OVERLAPPING;
            discardProposedNewTime(state, business);
            if (reason == AvailabilityReason.IN_PAST) {
                state.setPendingOperationNewDate(null);
            }
            return finish(state, business, replyFormatter.rescheduleUnavailable(reason),
                    ConversationIntent.RESCHEDULE_APPOINTMENT, DETERMINISTIC_CONFIDENCE, null);
        }
        state.setPendingOperationAppointmentId(appointment.getId());
        state.setStage(ConversationStage.AWAITING_RESCHEDULE_CONFIRM);
        return finish(state, business, replyFormatter.reschedulePrompt(business, appointment, newStart),
                ConversationIntent.RESCHEDULE_APPOINTMENT, DETERMINISTIC_CONFIDENCE, null);
    }

    private ConversationResponse respondToRescheduleConfirmation(Business business, String message,
                                                                 ConversationState state, Customer customer) {
        if (confirmationClassifier.isSimpleAffirmation(message)) {
            return executeReschedule(business, state, customer);
        }
        if (confirmationClassifier.isSimpleNegation(message)) {
            return discardOperation(business, state);
        }
        // Cualquier otra cosa ("sí, pero a las 17", "no, mejor el viernes") es una modificación o
        // una aclaración: la propuesta anterior NO se ejecuta. Se intenta leer el nuevo horario.
        String startText = requestedStartText(business, state, message);
        Optional<AppointmentResponse> appointment = appointmentService.findModifiableForCustomer(
                business.getId(), customer.getId(), state.getPendingOperationAppointmentId());
        if (appointment.isEmpty()) {
            return operationNotModifiable(business, state);
        }
        if (startText == null) {
            if (state.getPendingOperationNewStartAt() == null) {
                return operationNotModifiable(business, state);
            }
            return finish(state, business, "Todavía no cambié nada. " + replyFormatter.reschedulePrompt(
                            business, appointment.get(), state.getPendingOperationNewStartAt()),
                    ConversationIntent.RESCHEDULE_APPOINTMENT, DETERMINISTIC_CONFIDENCE, null);
        }
        String error = applyOperationStart(state, business, startText, message, appointment.get());
        if (error != null) {
            discardProposedNewTime(state, business);
            return finish(state, business, error, ConversationIntent.RESCHEDULE_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE, null);
        }
        if (state.getPendingOperationNewStartAt() == null) {
            state.setStage(ConversationStage.AWAITING_RESCHEDULE_TIME);
            return finish(state, business, ASK_NEW_HOUR_REPLY, ConversationIntent.RESCHEDULE_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE, null);
        }
        return proposeReschedule(business, state, customer, appointment.get());
    }

    /**
     * El cliente pidió otro horario y no se pudo aplicar: el propuesto deja de estar pendiente (se
     * conserva la fecha), para que un "sí" posterior no lo ejecute.
     */
    private void discardProposedNewTime(ConversationState state, Business business) {
        if (state.getPendingOperationNewStartAt() != null) {
            state.setPendingOperationNewDate(state.getPendingOperationNewStartAt()
                    .atZone(ZoneId.of(business.getTimezone())).toLocalDate());
            state.setPendingOperationNewStartAt(null);
        }
        state.setStage(ConversationStage.AWAITING_RESCHEDULE_TIME);
    }

    private ConversationResponse executeReschedule(Business business, ConversationState state, Customer customer) {
        Instant newStart = state.getPendingOperationNewStartAt();
        Long appointmentId = state.getPendingOperationAppointmentId();
        if (newStart == null || appointmentId == null) {
            return operationNotModifiable(business, state);
        }
        try {
            AppointmentResponse updated = appointmentService.rescheduleForCustomer(
                    business.getId(), customer.getId(), appointmentId, newStart);
            if (updated == null || updated.getId() == null || !newStart.equals(updated.getStartAt())) {
                log.warn("rescheduleForCustomer devolvió un resultado inconsistente. businessId={}", business.getId());
                return operationFailed(business, state);
            }
            log.info("Cita reprogramada por el cliente tras confirmación. businessId={}, appointmentId={}",
                    business.getId(), updated.getId());
            state.clearPendingOperation();
            return finish(state, business, replyFormatter.rescheduleDone(business, updated),
                    ConversationIntent.RESCHEDULE_APPOINTMENT, CONFIRMED_BOOKING_CONFIDENCE, updated.getId());
        } catch (AppointmentNotFoundException | AppointmentNotModifiableException ex) {
            return operationNotModifiable(business, state);
        } catch (BusinessException ex) {
            // Revalidación dura: el horario dejó de estar libre entre la propuesta y el "sí".
            log.info("Revalidación al reprogramar rechazó el horario. businessId={}, exceptionMessage={}",
                    business.getId(), ex.getMessage());
            discardProposedNewTime(state, business);
            return finish(state, business, RESCHEDULE_SLOT_TAKEN_REPLY, ConversationIntent.RESCHEDULE_APPOINTMENT,
                    DETERMINISTIC_CONFIDENCE, null);
        } catch (RuntimeException ex) {
            log.error("Error al reprogramar una cita. businessId={}, exceptionType={}, exceptionMessage={}",
                    business.getId(), ex.getClass().getSimpleName(), ex.getMessage());
            return operationFailed(business, state);
        }
    }

    /**
     * Interpreta el texto de fecha/hora de la reprogramación sobre pending_operation_new_*, nunca
     * sobre el borrador de reserva. Devuelve un mensaje de error para el cliente, o {@code null} si
     * quedó resuelta una hora (newStartAt) o solo una fecha (newDate, falta la hora).
     *
     * <p>Una hora sin fecha cambia solo la hora: se combina con la fecha nueva ya indicada o, si no la
     * hay, con el día de la cita que se está moviendo ({@code current}; {@code null} si todavía no se
     * sabe cuál es, y en ese caso no se aplica nada). Nunca se asume "hoy".</p>
     */
    private String applyOperationStart(ConversationState state, Business business, String startAtText,
                                       String rawMessage, AppointmentResponse current) {
        ZoneId zone = ZoneId.of(business.getTimezone());
        boolean sameDay = businessDateTimeResolver.mentionsSameDay(rawMessage)
                || businessDateTimeResolver.mentionsSameDay(startAtText);
        LocalDate knownDate = state.getPendingOperationNewDate();
        if (knownDate == null && !sameDay && state.getPendingOperationNewStartAt() != null) {
            knownDate = state.getPendingOperationNewStartAt().atZone(zone).toLocalDate();
        }
        if (knownDate == null && current != null) {
            knownDate = current.getStartAt().atZone(zone).toLocalDate();
        }

        String text = businessDateTimeResolver.stripTimeContext(startAtText);
        if (text.isEmpty() && sameDay) {
            // "el mismo día", sin hora: queda la fecha y falta la hora.
            state.setPendingOperationNewDate(knownDate);
            state.setPendingOperationNewStartAt(null);
            return null;
        }
        boolean timeOnly = businessDateTimeResolver.isContextTime(text);
        if (timeOnly && knownDate == null) {
            return null;
        }

        try {
            Instant resolved = timeOnly
                    ? businessDateTimeResolver.resolveInContext(text, knownDate, business.getTimezone())
                    : businessDateTimeResolver.resolve(text, business.getTimezone());
            state.setPendingOperationNewStartAt(resolved);
            state.setPendingOperationNewDate(null);
            return null;
        } catch (UnresolvedTimeException unresolved) {
            state.setPendingOperationNewDate(unresolved.getResolvedDate());
            state.setPendingOperationNewStartAt(null);
            return unresolved.getMessage();
        } catch (MissingTimeException missingTime) {
            // "a la misma hora" conserva la de la cita; si ya había un horario propuesto y solo
            // cambió el día, se conserva la hora propuesta.
            Instant sameTimeAs = current != null && businessDateTimeResolver.mentionsSameTime(rawMessage)
                    ? current.getStartAt()
                    : state.getPendingOperationNewStartAt();
            if (sameTimeAs != null) {
                state.setPendingOperationNewStartAt(
                        atSameTime(missingTime.getResolvedDate(), sameTimeAs, business));
                state.setPendingOperationNewDate(null);
                return null;
            }
            state.setPendingOperationNewDate(missingTime.getResolvedDate());
            state.setPendingOperationNewStartAt(null);
            return null;
        } catch (BusinessException ex) {
            return ex.getMessage() != null ? ex.getMessage() : OPERATION_FAILED_REPLY;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Construcción de respuestas finales — el saludo es la única pieza de formateo con efecto
    // secundario (state.greeted), por eso se queda en el orquestador en vez de en el formatter.
    // ---------------------------------------------------------------------------------------

    private String withGreeting(ConversationState state, Business business, String continuation) {
        if (state.isGreeted()) {
            return continuation;
        }
        state.setGreeted(true);
        return replyFormatter.greetingPrefix(business) + continuation;
    }

    private ConversationResponse finish(ConversationState state, Business business, String reply,
                                         ConversationIntent intent, double confidence, Long appointmentId) {
        String finalReply = withGreeting(state, business, reply != null ? reply : DEFAULT_REPLY);
        return new ConversationResponse(finalReply, intent, confidence, appointmentId);
    }

    private ConversationResponse finishFromOutcome(ConversationState state, Business business,
                                                     DispatchOutcome outcome, ConversationIntent intent,
                                                     double fallbackConfidence) {
        double confidence = outcome.confidenceOverride() != null ? outcome.confidenceOverride() : fallbackConfidence;
        return finish(state, business, outcome.replyOverride(), intent, confidence, outcome.appointmentId());
    }

    // ---------------------------------------------------------------------------------------
    // Interacción con la IA (extracción de intención/entidades, nunca decisiones de negocio)
    // ---------------------------------------------------------------------------------------

    private ParsedAiReply askAi(Business business, ConversationState state, String message) {
        String systemPrompt = systemPromptBuilder.build(buildBusinessContext(business) + buildDraftContext(business, state));
        String rawAiReply = aiProvider.generateResponse(systemPrompt, message);
        ParsedAiReply parsed = withoutUnmentionedTime(parseAiReply(rawAiReply), message);

        log.info("Conversación IA recibida. businessId={}, intent={}, confidence={}",
                business.getId(), parsed.intent(), parsed.confidence());
        log.debug("Estado de la conversación antes de fusionar este turno. businessId={}, customerId={}, "
                        + "stage={}, serviceId={}, employeeId={}, pendingDate={}, startAt={}",
                business.getId(), state.getCustomerId(), state.getStage(), state.getPendingServiceId(),
                state.getPendingEmployeeId(), state.getPendingDate(), state.getPendingStartAt());

        return parsed;
    }

    /**
     * La hora la pone el cliente, nunca el modelo: si el mensaje no menciona ninguna, se descarta la
     * que la IA haya agregado a START_AT (el flujo la preguntará). Si el mensaje es solo un día, se usa
     * tal como lo escribió el cliente.
     */
    private ParsedAiReply withoutUnmentionedTime(ParsedAiReply parsed, String message) {
        if (businessDateTimeResolver.mentionsTime(message)) {
            return parsed;
        }
        String typed = businessDateTimeResolver.stripTimeContext(message);
        String startAt;
        if (businessDateTimeResolver.isDateOnly(typed)) {
            startAt = typed;
        } else if (parsed.startAtText() != null) {
            startAt = valueOrNull(businessDateTimeResolver.removeTime(parsed.startAtText()));
        } else {
            return parsed;
        }
        return new ParsedAiReply(parsed.intent(), parsed.confidence(), parsed.serviceName(), parsed.employeeName(),
                startAt, parsed.appointmentId(), parsed.reply(), parsed.hours());
    }

    /**
     * Servicios activos que corresponden al nombre indicado: el de nombre exacto (sin distinguir
     * mayúsculas ni acentos) si lo hay; si no, todos los que lo contienen.
     */
    private List<Service> findServicesByName(Long businessId, String serviceName) {
        String query = normalizeForNameMatch(serviceName);
        List<Service> matches = serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        businessId, serviceName.trim(), Pageable.unpaged())
                .getContent();
        if (matches.isEmpty()) {
            // La consulta distingue acentos: se repite sobre el catálogo normalizado.
            matches = activeServices(businessId).stream()
                    .filter(candidate -> normalizeForNameMatch(candidate.getName()).contains(query))
                    .toList();
        }
        List<Service> exact = matches.stream()
                .filter(candidate -> normalizeForNameMatch(candidate.getName()).equals(query))
                .toList();
        if (exact.size() == 1) {
            return exact;
        }
        return matches.stream()
                .sorted(Comparator.comparing((Service service) -> normalizeForNameMatch(service.getName()))
                        .thenComparing(Service::getId))
                .toList();
    }

    /** Muletillas que acompañan al nombre de un profesional y no forman parte de él. */
    private static final Set<String> EMPLOYEE_NAME_FILLERS = Set.of(
            "con", "el", "la", "don", "dona", "senor", "senora", "sr", "sra", "profesional", "por", "favor");

    /**
     * Profesionales activos que corresponden al nombre que extrajo la IA ("Juan", "Juan Gómez"): el
     * de nombre completo exacto si lo hay; si no, los que tienen en su nombre todas las palabras
     * indicadas. Se comparan palabras enteras, así "Juana" nunca es "Juan".
     */
    private List<Employee> findEmployeesByName(Long businessId, String employeeName) {
        List<String> words = Arrays.stream(normalizeForNameMatch(employeeName).split("[^\\p{L}\\p{N}]+"))
                .filter(word -> !word.isEmpty() && !EMPLOYEE_NAME_FILLERS.contains(word))
                .toList();
        if (words.isEmpty()) {
            return List.of();
        }
        List<Employee> matches = activeEmployees(businessId).stream()
                .filter(candidate -> nameWords(candidate).containsAll(words))
                .toList();
        List<Employee> exact = matches.stream()
                .filter(candidate -> nameWords(candidate).equals(words))
                .toList();
        return exact.isEmpty() ? matches : exact;
    }

    private List<String> nameWords(Employee employee) {
        return Arrays.asList(normalizeForNameMatch(replyFormatter.employeeDisplayName(employee))
                .split("[^\\p{L}\\p{N}]+"));
    }

    private String normalizeForNameMatch(String value) {
        String lower = value.trim().toLowerCase(Locale.ROOT);
        return java.text.Normalizer.normalize(lower, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /**
     * Servicios activos en orden determinístico (nombre normalizado, luego id): la base no
     * garantiza ningún orden, y la numeración del catálogo debe ser estable.
     */
    private List<Service> activeServices(Long businessId) {
        return serviceRepository.findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(
                        businessId, "", Pageable.unpaged()).getContent().stream()
                .sorted(Comparator.comparing((Service service) -> normalizeForNameMatch(service.getName()))
                        .thenComparing(Service::getId))
                .toList();
    }

    private String buildBusinessContext(Business business) {
        List<Service> services = activeServices(business.getId());
        List<Schedule> schedules = scheduleRepository.findActiveByBusiness(business.getId(), null, null);

        boolean rental = business.isSpaceRental();
        StringBuilder context = new StringBuilder("Negocio: ").append(business.getName()).append('\n');
        if (rental) {
            context.append("Este negocio alquila espacios (canchas, salones), no da turnos con profesionales. "
                    + "Cada opción de la lista es un tipo de espacio que se reserva por la duración indicada; "
                    + "SERVICE_NAME es ese tipo de espacio. El espacio puntual lo asigna el sistema: completá "
                    + "EMPLOYEE_NAME solo si el cliente nombra uno concreto (ej. \"la cancha 2\"). "
                    + "No hables de profesionales.\n");
        }

        if (services.isEmpty()) {
            context.append(rental ? "Todavía no hay espacios cargados.\n" : "Todavía no hay servicios cargados.\n");
        } else {
            context.append(rental ? "Espacios disponibles para reservar:\n" : "Servicios disponibles:\n");
            context.append(services.stream()
                    .map(service -> "- " + service.getName() + " (" + service.getDurationMinutes()
                            + " minutos, " + guaraniAmountFormatter.format(service.getPrice()) + ")")
                    .collect(Collectors.joining("\n")));
            context.append('\n');
        }

        if (schedules.isEmpty()) {
            context.append("Todavía no hay horarios de atención cargados.\n");
        } else {
            context.append(rental ? "Horarios de cada espacio:\n" : "Horarios de atención por empleado:\n");
            context.append(schedules.stream()
                    .map(schedule -> "- " + replyFormatter.employeeDisplayName(schedule.getEmployee()) + ": "
                            + schedule.getDayOfWeek() + " "
                            + schedule.getStartTime() + " a " + schedule.getEndTime())
                    .collect(Collectors.joining("\n")));
            context.append('\n');
        }

        return context.toString();
    }

    /**
     * Resume, en lenguaje natural, los datos de reserva ya recopilados en turnos anteriores
     * (servicio, profesional, fecha/hora) para que la IA nunca tenga que "adivinar" a partir de
     * un mensaje aislado. Es solo contexto informativo para la IA; el backend nunca delega en
     * ella la decisión de qué conservar (eso lo hace {@code mergeParsedIntoDraft}, que jamás pisa
     * un dato ya resuelto con uno ausente).
     */
    private String buildDraftContext(Business business, ConversationState state) {
        List<String> lines = new java.util.ArrayList<>();

        if (state.hasPendingService()) {
            serviceRepository.findByIdAndBusinessIdAndActiveTrue(state.getPendingServiceId(), business.getId())
                    .ifPresent(service -> lines.add("- Servicio ya elegido: " + service.getName()));
        }

        if (state.hasPendingEmployee()) {
            employeeRepository.findByIdAndBusinessIdAndActiveTrue(state.getPendingEmployeeId(), business.getId())
                    .ifPresent(employee -> lines.add((business.isSpaceRental() ? "- Espacio ya asignado: "
                            : "- Profesional ya elegido: ") + replyFormatter.employeeDisplayName(employee)));
        } else if (state.getLastReferencedEmployeeName() != null && !business.isSpaceRental()) {
            lines.add("- Último profesional del que se habló (si el cliente dice \"con él\"/\"con ella\"/"
                    + "\"el mismo\", se refiere a esta persona): " + state.getLastReferencedEmployeeName());
        }

        if (state.getPendingStartAt() != null) {
            ZonedDateTime local = state.getPendingStartAt().atZone(ZoneId.of(business.getTimezone()));
            lines.add("- Fecha y hora ya definidas: " + replyFormatter.describeDate(local));
            if (state.getPendingUnits() != null) {
                lines.add("- Cantidad de horas ya definida: " + state.getPendingUnits());
            }
        } else if (state.getPendingDate() != null) {
            lines.add("- Fecha ya definida (todavía falta la hora): "
                    + replyFormatter.describeDateOnly(state.getPendingDate(), ZoneId.of(business.getTimezone())));
        }

        if (lines.isEmpty()) {
            return "";
        }

        return "\nDatos que el cliente ya proporcionó en esta conversación (NO los vuelvas a pedir; si el "
                + "mensaje actual no menciona un dato nuevo, dejalo como NONE en tu respuesta, no repitas ni "
                + "cambies el valor ya conocido salvo que el cliente lo esté corrigiendo explícitamente):\n"
                + String.join("\n", lines) + "\n";
    }

    private ParsedAiReply parseAiReply(String raw) {
        String text = raw == null ? "" : raw;
        int replyIndex = text.indexOf(REPLY_MARKER);

        String headerSection = replyIndex >= 0 ? text.substring(0, replyIndex) : text;
        String reply = replyIndex >= 0 ? text.substring(replyIndex + REPLY_MARKER.length()).trim() : text.trim();

        Map<String, String> fields = new HashMap<>();
        for (String line : headerSection.split("\\R")) {
            int separator = line.indexOf(':');
            if (separator > 0) {
                fields.put(line.substring(0, separator).trim().toUpperCase(Locale.ROOT),
                        line.substring(separator + 1).trim());
            }
        }

        return new ParsedAiReply(
                parseIntent(fields.get("INTENT")),
                parseConfidence(fields.get("CONFIDENCE")),
                valueOrNull(fields.get("SERVICE_NAME")),
                valueOrNull(fields.get("EMPLOYEE_NAME")),
                valueOrNull(fields.get("START_AT")),
                parseLong(fields.get("APPOINTMENT_ID")),
                reply.isBlank() ? DEFAULT_REPLY : reply,
                parseUnits(fields.get("HOURS")));
    }

    private ConversationIntent parseIntent(String value) {
        if (value == null) {
            return ConversationIntent.UNKNOWN;
        }
        try {
            return ConversationIntent.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return ConversationIntent.UNKNOWN;
        }
    }

    private double parseConfidence(String value) {
        if (value == null) {
            return 0.0;
        }
        try {
            return Math.min(1.0, Math.max(0.0, Double.parseDouble(value.trim())));
        } catch (NumberFormatException ex) {
            return 0.0;
        }
    }

    private String valueOrNull(String value) {
        if (value == null || value.isBlank() || NONE_MARKER.equalsIgnoreCase(value.trim())) {
            return null;
        }
        return value.trim();
    }

    /** Campo HOURS de la IA: un entero, o null si no lo indicó (NONE, vacío o no numérico). */
    private Integer parseUnits(String value) {
        Long parsed = parseLong(value);
        return parsed != null && parsed > 0 && parsed <= Integer.MAX_VALUE ? parsed.intValue() : null;
    }

    private Long parseLong(String value) {
        String cleaned = valueOrNull(value);
        if (cleaned == null) {
            return null;
        }
        try {
            return Long.parseLong(cleaned);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private Business findActiveBusinessOrThrow(Long businessId) {
        return businessRepository.findByIdAndActiveTrue(businessId)
                .orElseThrow(() -> new ResourceNotFoundException("Negocio no encontrado con id " + businessId));
    }

    private record ParsedAiReply(ConversationIntent intent, double confidence, String serviceName,
                                  String employeeName, String startAtText, Long appointmentId, String reply,
                                  Integer hours) {
    }

    /**
     * Resultado de avanzar el flujo de reserva. replyOverride es el texto que el backend decidió
     * mostrar (pregunta del siguiente dato, confirmación, error de negocio). confidenceOverride
     * distinto de null fuerza la confianza reportada (una reserva confirmada por
     * AppointmentService es un hecho verificado, no una estimación del modelo).
     */
    private record DispatchOutcome(Long appointmentId, String replyOverride, Double confidenceOverride) {

        static DispatchOutcome reply(String replyOverride) {
            return new DispatchOutcome(null, replyOverride, null);
        }

        static DispatchOutcome bookingConfirmed(Long appointmentId, String reply) {
            return new DispatchOutcome(appointmentId, reply, CONFIRMED_BOOKING_CONFIDENCE);
        }
    }

}
