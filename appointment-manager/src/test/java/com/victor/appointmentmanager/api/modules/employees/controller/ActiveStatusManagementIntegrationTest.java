package com.victor.appointmentmanager.api.modules.employees.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.victor.appointmentmanager.api.modules.appointments.dto.request.CreateAppointmentRequest;
import com.victor.appointmentmanager.api.modules.auth.dto.request.RegisterRequest;
import com.victor.appointmentmanager.api.modules.customers.dto.request.CreateCustomerRequest;
import com.victor.appointmentmanager.api.modules.employees.dto.request.CreateEmployeeRequest;
import com.victor.appointmentmanager.api.modules.schedule.dto.request.CreateScheduleRequest;
import com.victor.appointmentmanager.api.modules.services.dto.request.CreateServiceRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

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

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
class ActiveStatusManagementIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("America/Asuncion");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private String token;
    private String suffix;

    @BeforeEach
    void setUp() throws Exception {
        suffix = UUID.randomUUID().toString();
        token = register("status-" + suffix + "@example.com").path("accessToken").asText();
    }

    // ---------- Services ----------

    @Test
    void servicesListFiltersByStatusAndDefaultsToActiveOnly() throws Exception {
        long activeId = createService("Corte");
        long inactiveId = createService("Barba");
        deactivateService(inactiveId);

        listServices(null).andExpect(jsonPath("$.data.content[*].id", hasItem((int) activeId)))
                .andExpect(jsonPath("$.data.content[*].id", not(hasItem((int) inactiveId))));
        listServices("true").andExpect(jsonPath("$.data.content[*].id", not(hasItem((int) inactiveId))));
        listServices("false").andExpect(jsonPath("$.data.content[*].id", hasItem((int) inactiveId)))
                .andExpect(jsonPath("$.data.content[*].id", not(hasItem((int) activeId))))
                .andExpect(jsonPath("$.data.content[0].active").value(false));
        listServices("all").andExpect(jsonPath("$.data.content[*].id", hasItem((int) activeId)))
                .andExpect(jsonPath("$.data.content[*].id", hasItem((int) inactiveId)));
    }

    @Test
    void servicesListRejectsInvalidActiveValue() throws Exception {
        listServices("maybe").andExpect(status().isBadRequest());
    }

    @Test
    void serviceCanBeDeactivatedAndReactivatedKeepingItsId() throws Exception {
        long id = createService("Corte");
        deactivateService(id);

        mockMvc.perform(patch("/api/services/" + id + "/activate").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(id))
                .andExpect(jsonPath("$.data.active").value(true));
    }

    @Test
    void activatingAnAlreadyActiveServiceIsConflict() throws Exception {
        long id = createService("Corte");

        mockMvc.perform(patch("/api/services/" + id + "/activate").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isConflict());
    }

    @Test
    void deactivatingAnAlreadyInactiveServiceIsConflict() throws Exception {
        long id = createService("Corte");
        deactivateService(id);

        mockMvc.perform(delete("/api/services/" + id).header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isConflict());
    }

    @Test
    void inactiveServiceNameCannotBeReusedButMustBeReactivated() throws Exception {
        long id = createService("Corte");
        deactivateService(id);

        mockMvc.perform(post("/api/services")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(serviceRequest("Corte"))))
                .andExpect(status().isConflict());
    }

    @Test
    void otherBusinessCannotModifyOrActivateMyService() throws Exception {
        long id = createService("Corte");
        deactivateService(id);
        String otherToken = register("other-" + suffix + "@example.com").path("accessToken").asText();

        mockMvc.perform(patch("/api/services/" + id + "/activate").header(HttpHeaders.AUTHORIZATION, bearer(otherToken)))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/services/" + id).header(HttpHeaders.AUTHORIZATION, bearer(otherToken)))
                .andExpect(status().isNotFound());
    }

    @Test
    void otherBusinessListingNeverIncludesMyInactiveServices() throws Exception {
        long id = createService("Corte");
        deactivateService(id);
        String otherToken = register("other2-" + suffix + "@example.com").path("accessToken").asText();

        mockMvc.perform(get("/api/services").param("active", "all")
                        .header(HttpHeaders.AUTHORIZATION, bearer(otherToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[*].id", not(hasItem((int) id))));
    }

    @Test
    void unauthenticatedRequestsAreRejected() throws Exception {
        mockMvc.perform(patch("/api/services/1/activate")).andExpect(status().isUnauthorized());
        mockMvc.perform(patch("/api/employees/1/activate")).andExpect(status().isUnauthorized());
    }

    // ---------- Employees ----------

    @Test
    void employeesListFiltersByStatusAndDefaultsToActiveOnly() throws Exception {
        long serviceId = createService("Corte");
        long activeId = createEmployee("Juan", "+59598" + suffix.substring(0, 7), Set.of(serviceId));
        long inactiveId = createEmployee("Pedro", "+59599" + suffix.substring(0, 7), Set.of(serviceId));
        deactivateEmployee(inactiveId);

        listEmployees(null).andExpect(jsonPath("$.data.content[*].id", hasItem((int) activeId)))
                .andExpect(jsonPath("$.data.content[*].id", not(hasItem((int) inactiveId))));
        listEmployees("false").andExpect(jsonPath("$.data.content[*].id", hasItem((int) inactiveId)))
                .andExpect(jsonPath("$.data.content[*].id", not(hasItem((int) activeId))))
                .andExpect(jsonPath("$.data.content[0].active").value(false));
        listEmployees("all").andExpect(jsonPath("$.data.content[*].id", hasItem((int) activeId)))
                .andExpect(jsonPath("$.data.content[*].id", hasItem((int) inactiveId)));
    }

    @Test
    void employeeCanBeDeactivatedAndReactivatedKeepingItsId() throws Exception {
        long serviceId = createService("Corte");
        long id = createEmployee("Juan", "+59598" + suffix.substring(0, 7), Set.of(serviceId));
        deactivateEmployee(id);

        mockMvc.perform(patch("/api/employees/" + id + "/activate").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(id))
                .andExpect(jsonPath("$.data.active").value(true))
                .andExpect(jsonPath("$.data.services[0].id").value(serviceId));
    }

    @Test
    void activatingAnAlreadyActiveEmployeeIsConflict() throws Exception {
        long serviceId = createService("Corte");
        long id = createEmployee("Juan", "+59598" + suffix.substring(0, 7), Set.of(serviceId));

        mockMvc.perform(patch("/api/employees/" + id + "/activate").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isConflict());
    }

    @Test
    void inactiveEmployeePhoneCannotBeReused() throws Exception {
        long serviceId = createService("Corte");
        String phone = "+59598" + suffix.substring(0, 7);
        long id = createEmployee("Juan", phone, Set.of(serviceId));
        deactivateEmployee(id);

        mockMvc.perform(post("/api/employees")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(employeeRequest("Otro", phone, Set.of(serviceId)))))
                .andExpect(status().isConflict());
    }

    @Test
    void employeeReactivationIsRejectedWhenItsOnlyServiceIsInactive() throws Exception {
        long serviceId = createService("Corte");
        long id = createEmployee("Juan", "+59598" + suffix.substring(0, 7), Set.of(serviceId));
        deactivateEmployee(id);
        deactivateService(serviceId);

        mockMvc.perform(patch("/api/employees/" + id + "/activate").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isConflict());
    }

    @Test
    void employeeReactivationDropsInactiveServicesFromAssignment() throws Exception {
        long keptService = createService("Corte");
        long droppedService = createService("Barba");
        long id = createEmployee("Juan", "+59598" + suffix.substring(0, 7), Set.of(keptService, droppedService));
        deactivateEmployee(id);
        deactivateService(droppedService);

        mockMvc.perform(patch("/api/employees/" + id + "/activate").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.services.length()").value(1))
                .andExpect(jsonPath("$.data.services[0].id").value(keptService));
    }

    @Test
    void otherBusinessCannotModifyOrActivateMyEmployee() throws Exception {
        long serviceId = createService("Corte");
        long id = createEmployee("Juan", "+59598" + suffix.substring(0, 7), Set.of(serviceId));
        deactivateEmployee(id);
        String otherToken = register("other3-" + suffix + "@example.com").path("accessToken").asText();

        mockMvc.perform(patch("/api/employees/" + id + "/activate").header(HttpHeaders.AUTHORIZATION, bearer(otherToken)))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/employees/" + id).header(HttpHeaders.AUTHORIZATION, bearer(otherToken)))
                .andExpect(status().isNotFound());
    }

    // ---------- Citas ----------

    @Test
    void deactivationIsBlockedWhileFuturePendingAppointmentsExist() throws Exception {
        Fixture f = createFixtureWithFutureAppointment();

        mockMvc.perform(delete("/api/services/" + f.serviceId).header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isConflict());
        mockMvc.perform(delete("/api/employees/" + f.employeeId).header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isConflict());

        // Sigue activo y la cita no fue tocada.
        listServices("true").andExpect(jsonPath("$.data.content[*].id", hasItem((int) f.serviceId)));
        mockMvc.perform(get("/api/appointments/" + f.appointmentId).header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(jsonPath("$.data.status").value("CONFIRMED"));
    }

    @Test
    void afterCancellingTheAppointmentResourcesCanBeDeactivatedAndHistoryIsKept() throws Exception {
        Fixture f = createFixtureWithFutureAppointment();
        mockMvc.perform(patch("/api/appointments/" + f.appointmentId + "/cancel")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk());

        deactivateEmployee(f.employeeId);
        deactivateService(f.serviceId);

        mockMvc.perform(get("/api/appointments/" + f.appointmentId).header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.employeeId").value(f.employeeId))
                .andExpect(jsonPath("$.data.serviceId").value(f.serviceId));
    }

    @Test
    void newBookingsWithInactiveEmployeeOrServiceAreRejected() throws Exception {
        Fixture f = createFixtureWithFutureAppointment();
        mockMvc.perform(patch("/api/appointments/" + f.appointmentId + "/cancel")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk());
        long otherService = createService("Barba");
        long otherEmployee = createEmployee("Pedro", "+59599" + suffix.substring(0, 7), Set.of(otherService));
        createFullDaySchedule(otherEmployee);
        deactivateEmployee(f.employeeId);
        deactivateService(otherService);

        // Empleado inactivo.
        mockMvc.perform(post("/api/appointments")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                appointmentRequest(f.customerId, f.employeeId, f.serviceId, f.startAt.plusSeconds(7200)))))
                .andExpect(status().isNotFound());
        // Servicio inactivo.
        mockMvc.perform(post("/api/appointments")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                appointmentRequest(f.customerId, otherEmployee, otherService, f.startAt.plusSeconds(7200)))))
                .andExpect(status().isNotFound());
    }

    // ---------- Helpers ----------

    private record Fixture(long serviceId, long employeeId, long customerId, long appointmentId, Instant startAt) {
    }

    private Fixture createFixtureWithFutureAppointment() throws Exception {
        long serviceId = createService("Corte");
        long employeeId = createEmployee("Juan", "+59598" + suffix.substring(0, 7), Set.of(serviceId));
        long customerId = createCustomer("Ana", "+59597" + suffix.substring(0, 7));
        createFullDaySchedule(employeeId);
        LocalDate nextMonday = LocalDate.now(ZONE).with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        Instant startAt = ZonedDateTime.of(nextMonday, LocalTime.of(9, 0), ZONE).toInstant();

        String response = mockMvc.perform(post("/api/appointments")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                appointmentRequest(customerId, employeeId, serviceId, startAt))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long appointmentId = objectMapper.readTree(response).path("data").path("id").asLong();
        return new Fixture(serviceId, employeeId, customerId, appointmentId, startAt);
    }

    private static String bearer(String value) {
        return "Bearer " + value;
    }

    private ResultActions listServices(String active) throws Exception {
        var request = get("/api/services").header(HttpHeaders.AUTHORIZATION, bearer(token));
        if (active != null) {
            request.param("active", active);
        }
        return mockMvc.perform(request);
    }

    private ResultActions listEmployees(String active) throws Exception {
        var request = get("/api/employees").header(HttpHeaders.AUTHORIZATION, bearer(token));
        if (active != null) {
            request.param("active", active);
        }
        return mockMvc.perform(request).andExpect(status().isOk());
    }

    private void deactivateService(long id) throws Exception {
        mockMvc.perform(delete("/api/services/" + id).header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk());
    }

    private void deactivateEmployee(long id) throws Exception {
        mockMvc.perform(delete("/api/employees/" + id).header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk());
    }

    private JsonNode register(String email) throws Exception {
        RegisterRequest request = new RegisterRequest();
        request.setOwnerFirstName("Ana");
        request.setOwnerLastName("Gómez");
        request.setEmail(email);
        request.setPassword("supersecret123");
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

    private CreateServiceRequest serviceRequest(String name) {
        CreateServiceRequest request = new CreateServiceRequest();
        request.setName(name);
        request.setDurationMinutes(30);
        request.setPrice(new BigDecimal("10.00"));
        request.setColor("#3B82F6");
        return request;
    }

    private CreateEmployeeRequest employeeRequest(String firstName, String phone, Set<Long> serviceIds) {
        CreateEmployeeRequest request = new CreateEmployeeRequest();
        request.setFirstName(firstName);
        request.setLastName("Pérez");
        request.setPhone(phone);
        request.setColor("#3B82F6");
        request.setServiceIds(serviceIds);
        return request;
    }

    private CreateAppointmentRequest appointmentRequest(long customerId, long employeeId, long serviceId,
                                                          Instant startAt) {
        CreateAppointmentRequest request = new CreateAppointmentRequest();
        request.setCustomerId(customerId);
        request.setEmployeeId(employeeId);
        request.setServiceId(serviceId);
        request.setStartAt(startAt);
        return request;
    }

    private long createService(String name) throws Exception {
        return postForId("/api/services", serviceRequest(name));
    }

    private long createEmployee(String firstName, String phone, Set<Long> serviceIds) throws Exception {
        return postForId("/api/employees", employeeRequest(firstName, phone, serviceIds));
    }

    private long createCustomer(String firstName, String phone) throws Exception {
        CreateCustomerRequest request = new CreateCustomerRequest();
        request.setFirstName(firstName);
        request.setLastName("Gómez");
        request.setPhone(phone);
        return postForId("/api/customers", request);
    }

    private void createFullDaySchedule(long employeeId) throws Exception {
        CreateScheduleRequest request = new CreateScheduleRequest();
        request.setEmployeeId(employeeId);
        request.setDayOfWeek(DayOfWeek.MONDAY);
        request.setStartTime(LocalTime.of(6, 0));
        request.setEndTime(LocalTime.of(22, 0));
        postForId("/api/schedules", request);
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
