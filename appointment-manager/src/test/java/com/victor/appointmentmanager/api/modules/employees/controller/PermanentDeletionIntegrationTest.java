package com.victor.appointmentmanager.api.modules.employees.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.victor.appointmentmanager.api.modules.ai.entity.ConversationState;
import com.victor.appointmentmanager.api.modules.ai.repository.ConversationStateRepository;
import com.victor.appointmentmanager.api.modules.ai.service.impl.CustomerIdentityResolver;
import com.victor.appointmentmanager.api.modules.appointments.dto.request.CreateAppointmentRequest;
import com.victor.appointmentmanager.api.modules.appointments.repository.AppointmentRepository;
import com.victor.appointmentmanager.api.modules.auth.dto.request.RegisterRequest;
import com.victor.appointmentmanager.api.modules.conversations.entity.Conversation;
import com.victor.appointmentmanager.api.modules.conversations.entity.ConversationMessage;
import com.victor.appointmentmanager.api.modules.conversations.enums.MessageDirection;
import com.victor.appointmentmanager.api.modules.conversations.enums.MessageSenderType;
import com.victor.appointmentmanager.api.modules.conversations.enums.MessageType;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationMessageRepository;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationRepository;
import com.victor.appointmentmanager.api.modules.customers.dto.request.CreateCustomerRequest;
import com.victor.appointmentmanager.api.modules.customers.entity.Customer;
import com.victor.appointmentmanager.api.modules.employees.dto.request.CreateEmployeeRequest;
import com.victor.appointmentmanager.api.modules.schedule.dto.request.CreateScheduleRequest;
import com.victor.appointmentmanager.api.modules.services.dto.request.CreateServiceRequest;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Corre contra H2 en memoria (no contra PostgreSQL real); ver el reporte de la tarea. */
@SpringBootTest
@AutoConfigureMockMvc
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
class PermanentDeletionIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("America/Asuncion");
    private static final String PASSWORD = "supersecret123";
    private static final String NOT_FOUND_ID = "999999";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ConversationRepository conversationRepository;
    @Autowired
    private ConversationMessageRepository messageRepository;
    @Autowired
    private ConversationStateRepository stateRepository;
    @Autowired
    private BusinessRepository businessRepository;
    @Autowired
    private CustomerIdentityResolver customerIdentityResolver;
    @MockitoSpyBean
    private AppointmentRepository appointmentRepository;

    private String token;
    private String suffix;

    @BeforeEach
    void setUp() throws Exception {
        suffix = UUID.randomUUID().toString();
        token = register("perm-" + suffix + "@example.com").path("accessToken").asText();
    }

    // ================= Servicios =================

    @Test
    void deletesInactiveServiceWithoutDependencies() throws Exception {
        long id = createService("Corte");
        deactivate("services", id, token);

        permanent("services", id, token).andExpect(status().isOk());

        assertThat(count("services", id)).isZero();
    }

    @Test
    void rejectsActiveService() throws Exception {
        long id = createService("Corte");

        permanent("services", id, token).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("Primero debe desactivar el servicio antes de eliminarlo definitivamente."));
        assertThat(count("services", id)).isEqualTo(1);
    }

    @Test
    void rejectsServiceLinkedToActiveEmployee() throws Exception {
        long serviceId = createService("Corte");
        createEmployee("Juan", phone(1), Set.of(serviceId));
        deactivate("services", serviceId, token);

        permanent("services", serviceId, token).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("No se puede eliminar definitivamente el servicio porque "
                        + "está vinculado a uno o más empleados."));
    }

    @Test
    void rejectsServiceLinkedToInactiveEmployeeAndKeepsTheAssociation() throws Exception {
        long serviceId = createService("Corte");
        long employeeId = createEmployee("Juan", phone(1), Set.of(serviceId));
        deactivate("employees", employeeId, token);
        deactivate("services", serviceId, token);

        permanent("services", serviceId, token).andExpect(status().isConflict());

        assertThat(jdbc.queryForObject("select count(*) from employee_services where service_id = ?",
                Integer.class, serviceId)).isEqualTo(1);
    }

    @Test
    void rejectsServiceWithCancelledCompletedAndFutureAppointments() throws Exception {
        Fixture f = fixtureWithFutureAppointment();

        // Futura (confirmada): el servicio ni siquiera se puede desactivar; se fuerza el estado inactivo.
        jdbc.update("update services set active = false where id = ?", f.serviceId);
        permanent("services", f.serviceId, token).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("No se puede eliminar definitivamente el servicio porque tiene citas asociadas."));

        setStatus(f.appointmentId, "CANCELLED");
        permanent("services", f.serviceId, token).andExpect(status().isConflict());

        setStatus(f.appointmentId, "COMPLETED");
        permanent("services", f.serviceId, token).andExpect(status().isConflict());

        assertThat(count("services", f.serviceId)).isEqualTo(1);
        assertThat(count("appointments", f.appointmentId)).isEqualTo(1);
    }

    @Test
    void servicePermanentDeleteOfAnotherBusinessIsNotFoundAndLeavesItIntact() throws Exception {
        long id = createService("Corte");
        deactivate("services", id, token);
        String otherToken = register("other-" + suffix + "@example.com").path("accessToken").asText();

        permanent("services", id, otherToken).andExpect(status().isNotFound());
        permanent("services", Long.parseLong(NOT_FOUND_ID), token).andExpect(status().isNotFound());

        assertThat(count("services", id)).isEqualTo(1);
    }

    // ================= Empleados =================

    @Test
    void deletesInactiveEmployeeWithItsSchedulesAndAssignmentsOnly() throws Exception {
        long serviceId = createService("Corte");
        long employeeId = createEmployee("Juan", phone(1), Set.of(serviceId));
        long otherEmployeeId = createEmployee("Pedro", phone(2), Set.of(serviceId));
        createSchedule(employeeId, DayOfWeek.MONDAY);
        long inactiveScheduleId = createSchedule(employeeId, DayOfWeek.TUESDAY);
        createSchedule(otherEmployeeId, DayOfWeek.MONDAY);
        mockMvc.perform(delete("/api/schedules/" + inactiveScheduleId).header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk());
        deactivate("employees", employeeId, token);

        permanent("employees", employeeId, token).andExpect(status().isOk());

        assertThat(count("employees", employeeId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from employee_schedules where employee_id = ?",
                Integer.class, employeeId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from employee_services where employee_id = ?",
                Integer.class, employeeId)).isZero();
        // Nada de otros empleados ni el servicio fueron tocados.
        assertThat(jdbc.queryForObject("select count(*) from employee_schedules where employee_id = ?",
                Integer.class, otherEmployeeId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from employee_services where employee_id = ?",
                Integer.class, otherEmployeeId)).isEqualTo(1);
        assertThat(count("services", serviceId)).isEqualTo(1);
    }

    @Test
    void rejectsActiveEmployee() throws Exception {
        long serviceId = createService("Corte");
        long id = createEmployee("Juan", phone(1), Set.of(serviceId));

        permanent("employees", id, token).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("Primero debe desactivar el empleado antes de eliminarlo definitivamente."));
    }

    @Test
    void rejectsEmployeeWithCancelledAndCompletedAppointments() throws Exception {
        Fixture f = fixtureWithFutureAppointment();
        setStatus(f.appointmentId, "CANCELLED");
        deactivate("employees", f.employeeId, token);

        permanent("employees", f.employeeId, token).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("No se puede eliminar definitivamente el empleado porque tiene citas asociadas."));

        setStatus(f.appointmentId, "COMPLETED");
        permanent("employees", f.employeeId, token).andExpect(status().isConflict());

        assertThat(count("employees", f.employeeId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from employee_schedules where employee_id = ?",
                Integer.class, f.employeeId)).isEqualTo(1);
        assertThat(count("appointments", f.appointmentId)).isEqualTo(1);
    }

    @Test
    void employeeIntegrityViolationRollsBackTheScheduleDeletion() throws Exception {
        Fixture f = fixtureWithFutureAppointment();
        setStatus(f.appointmentId, "CANCELLED");
        deactivate("employees", f.employeeId, token);
        // Simula la carrera: la verificación en Java no ve la cita, así que solo el FK real puede frenar.
        doReturn(false).when(appointmentRepository).existsByBusinessIdAndEmployeeId(anyLong(), anyLong());

        permanent("employees", f.employeeId, token).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsStringIgnoringCase("constraint"))));

        assertThat(count("employees", f.employeeId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from employee_schedules where employee_id = ?",
                Integer.class, f.employeeId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from employee_services where employee_id = ?",
                Integer.class, f.employeeId)).isEqualTo(1);
        assertThat(count("appointments", f.appointmentId)).isEqualTo(1);
    }

    @Test
    void employeePermanentDeleteOfAnotherBusinessIsNotFoundAndLeavesItIntact() throws Exception {
        long serviceId = createService("Corte");
        long id = createEmployee("Juan", phone(1), Set.of(serviceId));
        deactivate("employees", id, token);
        String otherToken = register("other2-" + suffix + "@example.com").path("accessToken").asText();

        permanent("employees", id, otherToken).andExpect(status().isNotFound());

        assertThat(count("employees", id)).isEqualTo(1);
    }

    // ================= Clientes =================

    @Test
    void deletesActiveAndInactiveCustomersWithoutAppointments() throws Exception {
        long activeId = createCustomer("Ana", phone(1));
        long inactiveId = createCustomer("Luis", phone(2));
        deactivate("customers", inactiveId, token);

        permanent("customers", activeId, token).andExpect(status().isOk());
        permanent("customers", inactiveId, token).andExpect(status().isOk());

        assertThat(count("customers", activeId)).isZero();
        assertThat(count("customers", inactiveId)).isZero();
    }

    @Test
    void rejectsCustomerWithCancelledAndCompletedAppointments() throws Exception {
        Fixture f = fixtureWithFutureAppointment();

        permanent("customers", f.customerId, token).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("No se puede eliminar definitivamente el cliente porque tiene citas asociadas."));
        setStatus(f.appointmentId, "CANCELLED");
        permanent("customers", f.customerId, token).andExpect(status().isConflict());
        setStatus(f.appointmentId, "COMPLETED");
        permanent("customers", f.customerId, token).andExpect(status().isConflict());

        assertThat(count("customers", f.customerId)).isEqualTo(1);
    }

    @Test
    void keepsWhatsAppHistoryButUnlinksOnlyTheDeletedCustomerAndClearsItsBotState() throws Exception {
        long customerId = createCustomer("Ana", phone(1));
        long otherCustomerId = createCustomer("Luis", phone(2));
        long businessId = businessOf(customerId);

        Conversation conversation = conversation(businessId, customerId, phone(1));
        Conversation otherConversation = conversation(businessId, otherCustomerId, phone(2));
        ConversationMessage message = message(conversation.getId(), businessId, customerId, "hola");
        ConversationMessage otherMessage = message(otherConversation.getId(), businessId, otherCustomerId, "buenas");
        long stateId = state(businessId, customerId, phone(1));
        long otherStateId = state(businessId, otherCustomerId, phone(2));

        permanent("customers", customerId, token).andExpect(status().isOk());

        assertThat(count("customers", customerId)).isZero();
        assertThat(conversationRepository.findById(conversation.getId()).orElseThrow().getCustomerId()).isNull();
        ConversationMessage keptMessage = messageRepository.findById(message.getId()).orElseThrow();
        assertThat(keptMessage.getCustomerId()).isNull();
        assertThat(keptMessage.getContent()).isEqualTo("hola");
        assertThat(stateRepository.findById(stateId)).isEmpty();
        // El otro cliente del mismo negocio no se ve afectado.
        assertThat(conversationRepository.findById(otherConversation.getId()).orElseThrow().getCustomerId())
                .isEqualTo(otherCustomerId);
        assertThat(messageRepository.findById(otherMessage.getId()).orElseThrow().getCustomerId())
                .isEqualTo(otherCustomerId);
        assertThat(stateRepository.findById(otherStateId)).isPresent();
    }

    @Test
    void doesNotTouchConversationDataOfAnotherBusinessThatReusesTheSameCustomerId() throws Exception {
        long customerId = createCustomer("Ana", phone(1));
        long businessId = businessOf(customerId);
        long foreignBusinessId = businessId + 10_000;
        Conversation foreign = conversation(foreignBusinessId, customerId, phone(1));
        long foreignStateId = state(foreignBusinessId, customerId, phone(1));

        permanent("customers", customerId, token).andExpect(status().isOk());

        assertThat(conversationRepository.findById(foreign.getId()).orElseThrow().getCustomerId())
                .isEqualTo(customerId);
        assertThat(stateRepository.findById(foreignStateId)).isPresent();
    }

    @Test
    void deletedCustomerWritingAgainGetsANewRecordWithoutReviving() throws Exception {
        String phone = phone(1);
        long customerId = createCustomer("Ana", phone);
        long businessId = businessOf(customerId);
        permanent("customers", customerId, token).andExpect(status().isOk());

        assertThat(customerIdentityResolver.findActive(businessId, phone)).isEmpty();
        Business business = businessRepository.findById(businessId).orElseThrow();
        Customer recreated = customerIdentityResolver.createFromName(business, phone, "Ana Gómez");

        assertThat(recreated.getId()).isNotEqualTo(customerId);
        assertThat(count("customers", customerId)).isZero();
        assertThat(count("customers", recreated.getId())).isEqualTo(1);
    }

    @Test
    void customerPermanentDeleteOfAnotherBusinessIsNotFoundAndLeavesItIntact() throws Exception {
        long id = createCustomer("Ana", phone(1));
        String otherToken = register("other3-" + suffix + "@example.com").path("accessToken").asText();

        permanent("customers", id, otherToken).andExpect(status().isNotFound());

        assertThat(count("customers", id)).isEqualTo(1);
    }

    // ================= Seguridad =================

    @Test
    void ownerAndAdminMayDeletePermanentlyButStaffAndAnonymousMayNot() throws Exception {
        String adminToken = createAndLogin("ADMIN");
        String staffToken = createAndLogin("STAFF");
        long serviceId = createService("Corte");
        deactivate("services", serviceId, token);
        long customerId = createCustomer("Ana", phone(1));
        long employeeId = createEmployee("Juan", phone(2), Set.of(createService("Barba")));
        deactivate("employees", employeeId, token);

        for (String[] target : new String[][]{{"services", "" + serviceId},
                {"customers", "" + customerId}, {"employees", "" + employeeId}}) {
            long id = Long.parseLong(target[1]);
            permanent(target[0], id, staffToken).andExpect(status().isForbidden());
            mockMvc.perform(delete("/api/" + target[0] + "/" + id + "/permanent"))
                    .andExpect(status().isUnauthorized());
            assertThat(count(target[0], id)).isEqualTo(1);
        }

        permanent("services", serviceId, adminToken).andExpect(status().isOk());
        permanent("employees", employeeId, token).andExpect(status().isOk());
        permanent("customers", customerId, adminToken).andExpect(status().isOk());
    }

    // ================= Regresión =================

    @Test
    void plainDeleteStillOnlyDeactivatesAndActivateStillWorks() throws Exception {
        long serviceId = createService("Corte");
        long employeeId = createEmployee("Juan", phone(1), Set.of(serviceId));
        long customerId = createCustomer("Ana", phone(2));

        deactivate("employees", employeeId, token);
        deactivate("customers", customerId, token);
        deactivate("services", serviceId, token);

        assertThat(count("services", serviceId)).isEqualTo(1);
        assertThat(count("employees", employeeId)).isEqualTo(1);
        assertThat(count("customers", customerId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select active from services where id = ?", Boolean.class, serviceId))
                .isFalse();

        mockMvc.perform(patch("/api/services/" + serviceId + "/activate")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.active").value(true));
        mockMvc.perform(get("/api/services").param("active", "all")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content[0].id").value(serviceId));
    }

    // ================= Helpers =================

    private record Fixture(long serviceId, long employeeId, long customerId, long appointmentId) {
    }

    private Fixture fixtureWithFutureAppointment() throws Exception {
        long serviceId = createService("Corte");
        long employeeId = createEmployee("Juan", phone(1), Set.of(serviceId));
        long customerId = createCustomer("Ana", phone(2));
        createSchedule(employeeId, DayOfWeek.MONDAY);
        LocalDate nextMonday = LocalDate.now(ZONE).with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        Instant startAt = ZonedDateTime.of(nextMonday, LocalTime.of(9, 0), ZONE).toInstant();

        CreateAppointmentRequest request = new CreateAppointmentRequest();
        request.setCustomerId(customerId);
        request.setEmployeeId(employeeId);
        request.setServiceId(serviceId);
        request.setStartAt(startAt);
        long appointmentId = postForId("/api/appointments", request);
        return new Fixture(serviceId, employeeId, customerId, appointmentId);
    }

    private void setStatus(long appointmentId, String status) {
        jdbc.update("update appointments set status = ? where id = ?", status, appointmentId);
    }

    private int count(String table, long id) {
        return jdbc.queryForObject("select count(*) from " + table + " where id = ?", Integer.class, id);
    }

    private long businessOf(long customerId) {
        return jdbc.queryForObject("select business_id from customers where id = ?", Long.class, customerId);
    }

    private String phone(int n) {
        return "+5959" + n + suffix.substring(0, 6);
    }

    private static String bearer(String value) {
        return "Bearer " + value;
    }

    private ResultActions permanent(String module, long id, String bearerToken) throws Exception {
        return mockMvc.perform(delete("/api/" + module + "/" + id + "/permanent")
                .header(HttpHeaders.AUTHORIZATION, bearer(bearerToken)));
    }

    private void deactivate(String module, long id, String bearerToken) throws Exception {
        mockMvc.perform(delete("/api/" + module + "/" + id).header(HttpHeaders.AUTHORIZATION, bearer(bearerToken)))
                .andExpect(status().isOk());
    }

    private Conversation conversation(long businessId, Long customerId, String phone) {
        Conversation conversation = new Conversation();
        conversation.setBusinessId(businessId);
        conversation.setCustomerId(customerId);
        conversation.setSenderPhone(phone);
        conversation.setStartedAt(Instant.now());
        return conversationRepository.save(conversation);
    }

    private ConversationMessage message(long conversationId, long businessId, Long customerId, String content) {
        ConversationMessage message = new ConversationMessage();
        message.setConversationId(conversationId);
        message.setBusinessId(businessId);
        message.setCustomerId(customerId);
        message.setDirection(MessageDirection.INBOUND);
        message.setSenderType(MessageSenderType.CUSTOMER);
        message.setMessageType(MessageType.TEXT);
        message.setContent(content);
        return messageRepository.save(message);
    }

    private long state(long businessId, Long customerId, String phone) {
        ConversationState state = new ConversationState();
        state.setBusinessId(businessId);
        state.setCustomerId(customerId);
        state.setCustomerPhone(phone);
        return stateRepository.save(state).getId();
    }

    private JsonNode register(String email) throws Exception {
        RegisterRequest request = new RegisterRequest();
        request.setOwnerFirstName("Ana");
        request.setOwnerLastName("Gómez");
        request.setEmail(email);
        request.setPassword(PASSWORD);
        request.setBusinessName("Negocio " + UUID.randomUUID());
        request.setBusinessPhone("+595981000000");
        request.setBusinessTimezone("America/Asuncion");

        String response = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data");
    }

    private String createAndLogin(String role) throws Exception {
        String email = role.toLowerCase() + "-" + UUID.randomUUID() + "@example.com";
        ObjectNode body = objectMapper.createObjectNode();
        body.put("firstName", "Luis").put("lastName", "Gómez").put("email", email)
                .put("password", PASSWORD).put("role", role);
        mockMvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.toString()))
                .andExpect(status().isCreated());

        ObjectNode login = objectMapper.createObjectNode();
        login.put("email", email).put("password", PASSWORD);
        String response = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(login.toString()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data").path("accessToken").asText();
    }

    private long createService(String name) throws Exception {
        CreateServiceRequest request = new CreateServiceRequest();
        request.setName(name);
        request.setDurationMinutes(30);
        request.setPrice(new BigDecimal("10.00"));
        request.setColor("#3B82F6");
        return postForId("/api/services", request);
    }

    private long createEmployee(String firstName, String phone, Set<Long> serviceIds) throws Exception {
        CreateEmployeeRequest request = new CreateEmployeeRequest();
        request.setFirstName(firstName);
        request.setLastName("Pérez");
        request.setPhone(phone);
        request.setColor("#3B82F6");
        request.setServiceIds(serviceIds);
        return postForId("/api/employees", request);
    }

    private long createCustomer(String firstName, String phone) throws Exception {
        CreateCustomerRequest request = new CreateCustomerRequest();
        request.setFirstName(firstName);
        request.setLastName("Gómez");
        request.setPhone(phone);
        return postForId("/api/customers", request);
    }

    private long createSchedule(long employeeId, DayOfWeek day) throws Exception {
        CreateScheduleRequest request = new CreateScheduleRequest();
        request.setEmployeeId(employeeId);
        request.setDayOfWeek(day);
        request.setStartTime(LocalTime.of(6, 0));
        request.setEndTime(LocalTime.of(22, 0));
        return postForId("/api/schedules", request);
    }

    private long postForId(String url, Object body) throws Exception {
        String response = mockMvc.perform(post(url)
                        .header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data").path("id").asLong();
    }

}
