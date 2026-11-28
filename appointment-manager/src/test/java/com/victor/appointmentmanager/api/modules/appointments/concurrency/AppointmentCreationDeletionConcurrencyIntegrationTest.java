package com.victor.appointmentmanager.api.modules.appointments.concurrency;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.victor.appointmentmanager.api.common.exception.BusinessException;
import com.victor.appointmentmanager.api.common.exception.ResourceNotFoundException;
import com.victor.appointmentmanager.api.modules.appointments.dto.request.CreateAppointmentRequest;
import com.victor.appointmentmanager.api.modules.appointments.dto.request.RescheduleAppointmentRequest;
import com.victor.appointmentmanager.api.modules.appointments.repository.AppointmentRepository;
import com.victor.appointmentmanager.api.modules.appointments.service.AppointmentService;
import com.victor.appointmentmanager.api.modules.auth.dto.request.RegisterRequest;
import com.victor.appointmentmanager.api.modules.customers.dto.request.CreateCustomerRequest;
import com.victor.appointmentmanager.api.modules.customers.exception.CustomerNotFoundException;
import com.victor.appointmentmanager.api.modules.customers.repository.CustomerRepository;
import com.victor.appointmentmanager.api.modules.employees.dto.request.CreateEmployeeRequest;
import com.victor.appointmentmanager.api.modules.employees.repository.EmployeeRepository;
import com.victor.appointmentmanager.api.modules.schedule.dto.request.CreateScheduleRequest;
import com.victor.appointmentmanager.api.modules.services.dto.request.CreateServiceRequest;
import com.victor.appointmentmanager.api.modules.services.repository.ServiceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GS-DELETE-003: creación de citas vs. eliminación definitiva de cliente, empleado o servicio, con hilos
 * reales y latches que fuerzan cada entrelazado. Corre contra H2 en memoria (no PostgreSQL); ver las
 * limitaciones documentadas en el reporte de la tarea.
 */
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
class AppointmentCreationDeletionConcurrencyIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("America/Asuncion");
    private static final long WAIT_SECONDS = 20;
    /** Tiempo durante el cual se comprueba que la otra operación sigue bloqueada (< lock timeout de H2). */
    private static final long BLOCKED_PROBE_MILLIS = 500;
    private static final String PASSWORD = "supersecret123";
    private static final String SHARE = "findByIdAndBusinessIdForShare";
    private static final String UPDATE = "findByIdAndBusinessIdForUpdate";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private AppointmentService appointmentService;

    private ExecutorService pool;
    private String token;
    private long businessId;
    private String suffix;

    @BeforeEach
    void setUp() throws Exception {
        pool = Executors.newFixedThreadPool(12);
        suffix = UUID.randomUUID().toString().substring(0, 8);
        token = register("appt-" + suffix + "@example.com").path("accessToken").asText();
        businessId = jdbc.queryForObject("select business_id from users where email = ?", Long.class,
                "appt-" + suffix + "@example.com");
    }

    @AfterEach
    void tearDown() {
        LockHook.current = null;
        pool.shutdownNow();
    }

    // ============ Regresión: creación normal (API y punto de entrada del bot) ============

    @Test
    void createsAppointmentsNormallyThroughTheApiAndThroughTheBotEntryPoint() throws Exception {
        World w = world();

        mockMvc.perform(post("/api/appointments")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request(w, 0))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("CONFIRMED"));
        // El bot llama a la misma firma create(businessId, request) que se prueba aquí.
        assertThat(appointmentService.create(businessId, request(w, 1)).getId()).isNotNull();

        assertThat(appointmentsOfCustomer(w.customerId)).isEqualTo(2);
        assertNoOrphans();
    }

    // ============ Entrelazados forzados: cliente ============

    /** La cita toma sus bloqueos primero: la eliminación espera, ve la cita y se rechaza. */
    @Test
    void creationHoldingTheCustomerLockFirstMakesDeletionWaitAndThenBeRejected() throws Exception {
        World w = world();
        CountDownLatch creationHoldsLock = new CountDownLatch(1);
        CountDownLatch letCreationCommit = new CountDownLatch(1);
        pauseOnce(CustomerRepository.class, SHARE, w.customerId, creationHoldsLock, letCreationCommit);

        Future<Object> creation = pool.submit(() -> appointmentService.create(businessId, request(w, 0)));
        await(creationHoldsLock);
        Future<Integer> deletion = pool.submit(() -> permanentDelete("customers", w.customerId));

        assertStillBlocked(deletion);
        letCreationCommit.countDown();
        creation.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThat(deletion.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(409);
        assertThat(count("customers", w.customerId)).isEqualTo(1);
        assertThat(appointmentsOfCustomer(w.customerId)).isEqualTo(1);
        assertNoOrphans();
    }

    /** La eliminación toma su bloqueo primero: la cita falla con la excepción funcional, nunca con SQL. */
    @Test
    void deletionHoldingTheCustomerLockFirstMakesCreationFailFunctionally() throws Exception {
        World w = world();
        CountDownLatch deletionHoldsLock = new CountDownLatch(1);
        CountDownLatch letDeletionCommit = new CountDownLatch(1);
        pauseOnce(CustomerRepository.class, UPDATE, w.customerId, deletionHoldsLock, letDeletionCommit);

        Future<Integer> deletion = pool.submit(() -> permanentDelete("customers", w.customerId));
        await(deletionHoldsLock);
        Future<Object> creation = pool.submit(() -> appointmentService.create(businessId, request(w, 0)));

        assertStillBlocked(creation);
        letDeletionCommit.countDown();

        assertThat(deletion.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(200);
        assertThat(failureOf(creation)).isInstanceOf(CustomerNotFoundException.class);
        assertThat(count("customers", w.customerId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from appointments where business_id = ?",
                Integer.class, businessId)).isZero();
        assertNoOrphans();
    }

    // ============ Entrelazados forzados: empleado y servicio ============

    @Test
    void employeeDeletionHoldingItsLockFirstMakesCreationFailWithNotFound() throws Exception {
        World w = world();
        deactivate("employees", w.employeeId);
        CountDownLatch deletionHoldsLock = new CountDownLatch(1);
        CountDownLatch letDeletionCommit = new CountDownLatch(1);
        pauseOnce(EmployeeRepository.class, UPDATE, w.employeeId, deletionHoldsLock, letDeletionCommit);

        Future<Integer> deletion = pool.submit(() -> permanentDelete("employees", w.employeeId));
        await(deletionHoldsLock);
        Future<Object> creation = pool.submit(() -> appointmentService.create(businessId, request(w, 0)));

        assertStillBlocked(creation);
        letDeletionCommit.countDown();

        assertThat(deletion.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(200);
        assertThat(failureOf(creation)).isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Empleado");
        assertThat(count("employees", w.employeeId)).isZero();
        assertThat(appointmentsOfCustomer(w.customerId)).isZero();
        assertNoOrphans();
    }

    @Test
    void serviceDeletionHoldingItsLockFirstMakesCreationFailWithNotFound() throws Exception {
        World w = world();
        long unlinkedServiceId = createService("Barba");
        deactivate("services", unlinkedServiceId);
        CountDownLatch deletionHoldsLock = new CountDownLatch(1);
        CountDownLatch letDeletionCommit = new CountDownLatch(1);
        pauseOnce(ServiceRepository.class, UPDATE, unlinkedServiceId, deletionHoldsLock, letDeletionCommit);
        CreateAppointmentRequest request = request(w, 0);
        request.setServiceId(unlinkedServiceId);

        Future<Integer> deletion = pool.submit(() -> permanentDelete("services", unlinkedServiceId));
        await(deletionHoldsLock);
        Future<Object> creation = pool.submit(() -> appointmentService.create(businessId, request));

        assertStillBlocked(creation);
        letDeletionCommit.countDown();

        assertThat(deletion.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(200);
        assertThat(failureOf(creation)).isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Servicio");
        assertThat(count("services", unlinkedServiceId)).isZero();
        assertNoOrphans();
    }

    /** Empleado activo: la eliminación espera a la cita y luego exige desactivarlo primero (409). */
    @Test
    void creationHoldingTheEmployeeLockFirstMakesDeletionWaitAndThenBeRejected() throws Exception {
        World w = world();
        CountDownLatch creationHoldsLock = new CountDownLatch(1);
        CountDownLatch letCreationCommit = new CountDownLatch(1);
        pauseOnce(EmployeeRepository.class, UPDATE, w.employeeId, creationHoldsLock, letCreationCommit);

        Future<Object> creation = pool.submit(() -> appointmentService.create(businessId, request(w, 0)));
        await(creationHoldsLock);
        Future<Integer> deletion = pool.submit(() -> permanentDelete("employees", w.employeeId));

        assertStillBlocked(deletion);
        letCreationCommit.countDown();
        creation.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThat(deletion.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(409);
        assertThat(count("employees", w.employeeId)).isEqualTo(1);
        assertThat(appointmentsOfCustomer(w.customerId)).isEqualTo(1);
        assertNoOrphans();
    }

    @Test
    void creationHoldingTheServiceLockFirstMakesDeletionWaitAndThenBeRejected() throws Exception {
        World w = world();
        CountDownLatch creationHoldsLock = new CountDownLatch(1);
        CountDownLatch letCreationCommit = new CountDownLatch(1);
        pauseOnce(ServiceRepository.class, SHARE, w.serviceId, creationHoldsLock, letCreationCommit);

        Future<Object> creation = pool.submit(() -> appointmentService.create(businessId, request(w, 0)));
        await(creationHoldsLock);
        Future<Integer> deletion = pool.submit(() -> permanentDelete("services", w.serviceId));

        assertStillBlocked(deletion);
        letCreationCommit.countDown();
        creation.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThat(deletion.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(409);
        assertThat(count("services", w.serviceId)).isEqualTo(1);
        assertThat(appointmentsOfCustomer(w.customerId)).isEqualTo(1);
        assertNoOrphans();
    }

    // ============ Doble reserva: dos operaciones sobre el mismo horario ============

    /** La segunda creación espera a la primera y, al revalidar, ve el horario ya ocupado. */
    @Test
    void twoSimultaneousCreationsOfTheSameSlotCreateOnlyOneAppointment() throws Exception {
        World w = world();
        CountDownLatch firstCheckedTheSlot = new CountDownLatch(1);
        CountDownLatch letFirstCommit = new CountDownLatch(1);
        pauseAfterOverlapCheck(firstCheckedTheSlot, letFirstCommit);

        Future<Object> first = pool.submit(() -> appointmentService.create(businessId, request(w, 0)));
        await(firstCheckedTheSlot);
        Future<Object> second = pool.submit(() -> appointmentService.create(businessId, request(w, 0)));

        assertStillBlocked(second);
        letFirstCommit.countDown();

        assertThat(failureOf(first)).isNull();
        assertThat(failureOf(second)).isInstanceOf(BusinessException.class).hasMessageContaining("superpone");
        assertThat(appointmentsOfCustomer(w.customerId)).isEqualTo(1);
    }

    /** Reprogramación del bot y creación apuntando al mismo horario libre. */
    @Test
    void aRescheduleAndACreationCannotTakeTheSameSlot() throws Exception {
        World w = world();
        long appointmentId = appointmentService.create(businessId, request(w, 0)).getId();
        Instant target = request(w, 4).getStartAt();
        CountDownLatch rescheduleCheckedTheSlot = new CountDownLatch(1);
        CountDownLatch letRescheduleCommit = new CountDownLatch(1);
        pauseAfterOverlapCheck(rescheduleCheckedTheSlot, letRescheduleCommit);

        Future<Object> reschedule = pool.submit(() -> appointmentService.rescheduleForCustomer(
                businessId, w.customerId, appointmentId, target));
        await(rescheduleCheckedTheSlot);
        Future<Object> creation = pool.submit(() -> appointmentService.create(businessId, request(w, 4)));

        assertStillBlocked(creation);
        letRescheduleCommit.countDown();

        assertThat(failureOf(reschedule)).isNull();
        assertThat(failureOf(creation)).isInstanceOf(BusinessException.class).hasMessageContaining("superpone");
        assertThat(appointmentsOfCustomer(w.customerId)).isEqualTo(1);
    }

    /** Dos citas distintas movidas a la vez (una desde el panel) al mismo horario. */
    @Test
    void twoReschedulesCannotTakeTheSameSlot() throws Exception {
        World w = world();
        long firstId = appointmentService.create(businessId, request(w, 0)).getId();
        long secondId = appointmentService.create(businessId, request(w, 1)).getId();
        Instant target = request(w, 4).getStartAt();
        CountDownLatch firstCheckedTheSlot = new CountDownLatch(1);
        CountDownLatch letFirstCommit = new CountDownLatch(1);
        pauseAfterOverlapCheck(firstCheckedTheSlot, letFirstCommit);

        Future<Object> byBot = pool.submit(() -> appointmentService.rescheduleForCustomer(
                businessId, w.customerId, firstId, target));
        await(firstCheckedTheSlot);
        Future<Object> byPanel = pool.submit(() -> appointmentService.reschedule(
                businessId, secondId, rescheduleTo(target)));

        assertStillBlocked(byPanel);
        letFirstCommit.countDown();

        assertThat(failureOf(byBot)).isNull();
        assertThat(failureOf(byPanel)).isInstanceOf(BusinessException.class).hasMessageContaining("superpone");
    }

    /** El panel y el bot sobre la MISMA cita se serializan sin bloquearse mutuamente. */
    @Test
    void thePanelAndTheBotReschedulingTheSameAppointmentNeverDeadlock() throws Exception {
        World w = world();
        long appointmentId = appointmentService.create(businessId, request(w, 0)).getId();
        CountDownLatch botCheckedTheSlot = new CountDownLatch(1);
        CountDownLatch letBotCommit = new CountDownLatch(1);
        pauseAfterOverlapCheck(botCheckedTheSlot, letBotCommit);

        Future<Object> byBot = pool.submit(() -> appointmentService.rescheduleForCustomer(
                businessId, w.customerId, appointmentId, request(w, 4).getStartAt()));
        await(botCheckedTheSlot);
        Future<Object> byPanel = pool.submit(() -> appointmentService.reschedule(
                businessId, appointmentId, rescheduleTo(request(w, 6).getStartAt())));

        assertStillBlocked(byPanel);
        letBotCommit.countDown();

        assertThat(failureOf(byBot)).isNull();
        assertThat(failureOf(byPanel)).isNull();
        assertThat(appointmentsOfCustomer(w.customerId)).isEqualTo(1);
    }

    private static RescheduleAppointmentRequest rescheduleTo(Instant startAt) {
        RescheduleAppointmentRequest request = new RescheduleAppointmentRequest();
        request.setStartAt(startAt);
        return request;
    }

    /** Pausa la primera operación justo después de comprobar que el horario está libre, sin haber confirmado. */
    private void pauseAfterOverlapCheck(CountDownLatch reached, CountDownLatch release) {
        AtomicBoolean first = new AtomicBoolean(true);
        LockHook.current = (call) -> {
            if (call.repository == AppointmentRepository.class && call.method.equals("existsOverlapping")
                    && first.getAndSet(false)) {
                reached.countDown();
                try {
                    if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("la prueba no liberó el latch");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        };
    }

    // ============ Secuenciales: eliminado antes, otro negocio, inactivos, historial ============

    @Test
    void recordsDeletedBeforeCreationStartsAreRejectedFunctionally() throws Exception {
        World w = world();
        assertThat(permanentDelete("customers", w.customerId)).isEqualTo(200);

        assertThatFails(() -> appointmentService.create(businessId, request(w, 0)), CustomerNotFoundException.class);

        World other = world2("b");
        deactivate("employees", other.employeeId);
        assertThat(permanentDelete("employees", other.employeeId)).isEqualTo(200);
        assertThatFails(() -> appointmentService.create(businessId, request(other, 0)),
                ResourceNotFoundException.class);
        assertNoOrphans();
    }

    @Test
    void recordsOfAnotherBusinessAreNotFoundAndNothingIsCreated() throws Exception {
        World mine = world();
        String otherToken = register("other-" + suffix + "@example.com").path("accessToken").asText();
        long foreignCustomer = createCustomerWith(otherToken, "Eva", phone(7));
        long foreignService = createServiceWith(otherToken, "Corte");
        long foreignEmployee = createEmployeeWith(otherToken, "Pedro", phone(8), Set.of(foreignService));

        CreateAppointmentRequest withForeignCustomer = request(mine, 0);
        withForeignCustomer.setCustomerId(foreignCustomer);
        assertThatFails(() -> appointmentService.create(businessId, withForeignCustomer),
                CustomerNotFoundException.class);

        CreateAppointmentRequest withForeignEmployee = request(mine, 0);
        withForeignEmployee.setEmployeeId(foreignEmployee);
        assertThatFails(() -> appointmentService.create(businessId, withForeignEmployee),
                ResourceNotFoundException.class);

        CreateAppointmentRequest withForeignService = request(mine, 0);
        withForeignService.setServiceId(foreignService);
        assertThatFails(() -> appointmentService.create(businessId, withForeignService),
                ResourceNotFoundException.class);

        long otherBusinessId = jdbc.queryForObject("select business_id from users where email = ?", Long.class,
                "other-" + suffix + "@example.com");
        assertThat(jdbc.queryForObject("select count(*) from appointments where business_id in (?, ?)",
                Integer.class, businessId, otherBusinessId)).isZero();
    }

    @Test
    void inactiveCustomerEmployeeOrServiceAreRejectedAfterTheLockIsTaken() throws Exception {
        World w = world();
        deactivate("customers", w.customerId);
        assertThatFails(() -> appointmentService.create(businessId, request(w, 0)), CustomerNotFoundException.class);

        World e = world2("e");
        deactivate("employees", e.employeeId);
        assertThatFails(() -> appointmentService.create(businessId, request(e, 0)), ResourceNotFoundException.class);

        World s = world2("s");
        deactivate("services", s.serviceId);
        assertThatFails(() -> appointmentService.create(businessId, request(s, 0)), ResourceNotFoundException.class);

        assertThat(jdbc.queryForObject("select count(*) from appointments where business_id = ?",
                Integer.class, businessId)).isZero();
    }

    @Test
    void existingAppointmentsAreKeptWhenALaterCreationLosesTheRace() throws Exception {
        World kept = world();
        assertThat(appointmentService.create(businessId, request(kept, 0)).getId()).isNotNull();
        World doomed = world2("d");
        assertThat(permanentDelete("customers", doomed.customerId)).isEqualTo(200);

        assertThatFails(() -> appointmentService.create(businessId, request(doomed, 3)),
                CustomerNotFoundException.class);

        assertThat(appointmentsOfCustomer(kept.customerId)).isEqualTo(1);
        assertThat(count("customers", kept.customerId)).isEqualTo(1);
        assertNoOrphans();
    }

    // ============ Estrés: sin deadlocks, resultados siempre consistentes ============

    @Test
    void manyConcurrentCreationsAgainstDeletionsNeverDeadlockAndStayConsistent() throws Exception {
        World survivor = world();
        World doomed = world2("x");
        int creators = 6;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> survivorCreations = new ArrayList<>();
        List<Future<Object>> doomedCreations = new ArrayList<>();
        for (int i = 0; i < creators; i++) {
            int slot = 2 + i;
            survivorCreations.add(pool.submit(() -> {
                start.await();
                return appointmentService.create(businessId, request(survivor, slot));
            }));
            doomedCreations.add(pool.submit(() -> {
                start.await();
                return appointmentService.create(businessId, request(doomed, slot));
            }));
        }
        Future<Integer> deletion = pool.submit(() -> {
            start.await();
            return permanentDelete("customers", doomed.customerId);
        });
        start.countDown();

        int deletionStatus = deletion.get(WAIT_SECONDS * 2, TimeUnit.SECONDS); // un deadlock sería un timeout
        for (Future<Object> creation : survivorCreations) {
            assertThat(failureOf(creation)).as("el cliente que sobrevive no debe fallar").isNull();
        }
        int created = 0;
        for (Future<Object> creation : doomedCreations) {
            Throwable failure = failureOf(creation);
            if (failure == null) {
                created++;
            } else {
                assertThat(failure).as("solo se admite la excepción funcional")
                        .isInstanceOf(CustomerNotFoundException.class);
            }
        }

        assertThat(appointmentsOfCustomer(survivor.customerId)).isEqualTo(creators);
        assertThat(appointmentsOfCustomer(doomed.customerId)).isEqualTo(created);
        if (deletionStatus == 200) {
            assertThat(created).as("eliminado => ninguna cita pudo crearse").isZero();
            assertThat(count("customers", doomed.customerId)).isZero();
        } else {
            assertThat(deletionStatus).isEqualTo(409);
            assertThat(created).as("rechazado => había al menos una cita").isGreaterThanOrEqualTo(1);
            assertThat(count("customers", doomed.customerId)).isEqualTo(1);
        }
        assertNoOrphans();
    }

    // ============ Helpers ============

    private record World(long customerId, long employeeId, long serviceId) {
    }

    private World world() throws Exception {
        return world2("a");
    }

    /** Un cliente, un servicio y un empleado (con horario completo los lunes) aislados por {@code tag}. */
    private World world2(String tag) throws Exception {
        long serviceId = createService("Corte-" + tag);
        long employeeId = createEmployeeWith(token, "Juan" + tag, phone(tag.hashCode() % 5 + 10), Set.of(serviceId));
        long customerId = createCustomerWith(token, "Ana" + tag, phone(tag.hashCode() % 5 + 20));
        CreateScheduleRequest schedule = new CreateScheduleRequest();
        schedule.setEmployeeId(employeeId);
        schedule.setDayOfWeek(DayOfWeek.MONDAY);
        schedule.setStartTime(LocalTime.of(6, 0));
        schedule.setEndTime(LocalTime.of(22, 0));
        postForId(token, "/api/schedules", schedule);
        return new World(customerId, employeeId, serviceId);
    }

    private CreateAppointmentRequest request(World w, int slot) {
        LocalDate nextMonday = LocalDate.now(ZONE).with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        Instant startAt = ZonedDateTime.of(nextMonday, LocalTime.of(7, 0), ZONE).plusMinutes(30L * slot).toInstant();
        CreateAppointmentRequest request = new CreateAppointmentRequest();
        request.setCustomerId(w.customerId);
        request.setEmployeeId(w.employeeId);
        request.setServiceId(w.serviceId);
        request.setStartAt(startAt);
        return request;
    }

    /**
     * Pausa la PRIMERA llamada al método dado del repositorio indicado y para el id dado, justo después de que
     * el repositorio real ya tomó su bloqueo (la transacción del llamador sigue abierta y lo conserva) y hasta
     * que la prueba libere {@code release}. Se usa un BeanPostProcessor y no un spy de Mockito porque este
     * último no puede invocar el método real de un repositorio Spring Data (interfaz con proxy).
     */
    private void pauseOnce(Class<?> repository, String methodName, long id, CountDownLatch reached,
                           CountDownLatch release) {
        AtomicBoolean first = new AtomicBoolean(true);
        LockHook.current = (call) -> {
            if (call.repository == repository && call.method.equals(methodName) && call.args != null
                    && call.args.length == 2 && call.args[0].equals(id) && call.args[1].equals(businessId)
                    && first.getAndSet(false)) {
                reached.countDown();
                try {
                    if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("la prueba no liberó el latch");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        };
    }

    record Call(Class<?> repository, String method, Object[] args) {
    }

    /** Punto de enganche de pruebas: se ejecuta tras cada llamada real a los tres repositorios. */
    static final class LockHook {
        static volatile Consumer<Call> current;
    }

    @TestConfiguration
    static class RepositoryHookConfig {
        @Bean
        static BeanPostProcessor repositoryLockHook() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    for (Class<?> type : List.of(CustomerRepository.class, EmployeeRepository.class,
                            ServiceRepository.class, AppointmentRepository.class)) {
                        if (type.isInstance(bean)) {
                            return wrap(bean, type);
                        }
                    }
                    return bean;
                }

                private Object wrap(Object target, Class<?> type) {
                    return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                            (proxy, method, args) -> {
                                Object result;
                                try {
                                    result = method.invoke(target, args);
                                } catch (InvocationTargetException ex) {
                                    throw ex.getCause();
                                }
                                Consumer<Call> hook = LockHook.current;
                                if (hook != null) {
                                    hook.accept(new Call(type, method.getName(), args));
                                }
                                return result;
                            });
                }
            };
        }
    }

    private void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(WAIT_SECONDS, TimeUnit.SECONDS)).as("hito alcanzado").isTrue();
    }

    private void assertStillBlocked(Future<?> future) throws Exception {
        try {
            future.get(BLOCKED_PROBE_MILLIS, TimeUnit.MILLISECONDS);
            throw new AssertionError("la operación debía estar esperando el bloqueo");
        } catch (TimeoutException expected) {
            // correcto: sigue esperando
        }
    }

    /** Devuelve la causa con la que terminó la tarea, o null si terminó bien. */
    private Throwable failureOf(Future<?> future) throws Exception {
        try {
            future.get(WAIT_SECONDS, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException ex) {
            return ex.getCause();
        }
    }

    private void assertThatFails(ThrowingRunnable action, Class<? extends Throwable> expected) {
        try {
            action.run();
        } catch (Throwable ex) {
            assertThat(ex).isInstanceOf(expected);
            return;
        }
        throw new AssertionError("se esperaba " + expected.getSimpleName());
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    /** Ninguna cita puede referenciar un cliente, empleado o servicio inexistente o de otro negocio. */
    private void assertNoOrphans() {
        assertThat(jdbc.queryForObject("select count(*) from appointments a where a.business_id = ? and ("
                + "not exists (select 1 from customers x where x.id = a.customer_id and x.business_id = a.business_id) "
                + "or not exists (select 1 from employees x where x.id = a.employee_id and x.business_id = a.business_id) "
                + "or not exists (select 1 from services x where x.id = a.service_id and x.business_id = a.business_id))",
                Integer.class, businessId)).as("citas con referencias huérfanas").isZero();
    }

    private int count(String table, long id) {
        return jdbc.queryForObject("select count(*) from " + table + " where id = ?", Integer.class, id);
    }

    private int appointmentsOfCustomer(long customerId) {
        return jdbc.queryForObject("select count(*) from appointments where customer_id = ?", Integer.class,
                customerId);
    }

    private String phone(int n) {
        return "+5959" + n + suffix;
    }

    private static String bearer(String value) {
        return "Bearer " + value;
    }

    private int permanentDelete(String module, long id) throws Exception {
        return mockMvc.perform(delete("/api/" + module + "/" + id + "/permanent")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andReturn().getResponse().getStatus();
    }

    private void deactivate(String module, long id) throws Exception {
        ResultActions result = mockMvc.perform(delete("/api/" + module + "/" + id)
                .header(HttpHeaders.AUTHORIZATION, bearer(token)));
        result.andExpect(status().isOk());
    }

    private long createService(String name) throws Exception {
        return createServiceWith(token, name);
    }

    private long createServiceWith(String bearerToken, String name) throws Exception {
        CreateServiceRequest request = new CreateServiceRequest();
        request.setName(name);
        request.setDurationMinutes(30);
        request.setPrice(new BigDecimal("10.00"));
        request.setColor("#3B82F6");
        return postForId(bearerToken, "/api/services", request);
    }

    private long createEmployeeWith(String bearerToken, String firstName, String phone, Set<Long> serviceIds)
            throws Exception {
        CreateEmployeeRequest request = new CreateEmployeeRequest();
        request.setFirstName(firstName);
        request.setLastName("Pérez");
        request.setPhone(phone);
        request.setColor("#3B82F6");
        request.setServiceIds(serviceIds);
        return postForId(bearerToken, "/api/employees", request);
    }

    private long createCustomerWith(String bearerToken, String firstName, String phone) throws Exception {
        CreateCustomerRequest request = new CreateCustomerRequest();
        request.setFirstName(firstName);
        request.setLastName("Gómez");
        request.setPhone(phone);
        return postForId(bearerToken, "/api/customers", request);
    }

    private long postForId(String bearerToken, String url, Object body) throws Exception {
        String response = mockMvc.perform(post(url)
                        .header(HttpHeaders.AUTHORIZATION, bearer(bearerToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data").path("id").asLong();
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

}
