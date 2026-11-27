package com.victor.appointmentmanager.api.modules.customers.concurrency;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.victor.appointmentmanager.api.modules.ai.entity.ConversationState;
import com.victor.appointmentmanager.api.modules.ai.repository.ConversationStateRepository;
import com.victor.appointmentmanager.api.modules.ai.service.impl.ConversationStateStore;
import com.victor.appointmentmanager.api.modules.ai.service.impl.CustomerIdentityResolver;
import com.victor.appointmentmanager.api.modules.auth.dto.request.RegisterRequest;
import com.victor.appointmentmanager.api.modules.conversations.entity.Conversation;
import com.victor.appointmentmanager.api.modules.conversations.enums.ConversationMode;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationMessageRepository;
import com.victor.appointmentmanager.api.modules.conversations.repository.ConversationRepository;
import com.victor.appointmentmanager.api.modules.conversations.service.ConversationMessageService;
import com.victor.appointmentmanager.api.modules.customers.dto.request.CreateCustomerRequest;
import com.victor.appointmentmanager.api.modules.customers.entity.Customer;
import com.victor.appointmentmanager.api.modules.customers.repository.CustomerRepository;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GS-DELETE-002: eliminación definitiva de un cliente vs. escrituras del bot de WhatsApp, con hilos reales
 * y latches que fuerzan cada entrelazado. Corre contra H2 en memoria (no PostgreSQL): ver las limitaciones
 * documentadas en el reporte de la tarea.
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
class CustomerDeletionWhatsAppConcurrencyIntegrationTest {

    private static final long WAIT_SECONDS = 20;
    /** Tiempo durante el cual se comprueba que la otra operación sigue bloqueada (< lock timeout de H2). */
    private static final long BLOCKED_PROBE_MILLIS = 500;
    private static final String PASSWORD = "supersecret123";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private ConversationMessageService conversationMessageService;
    @Autowired
    private ConversationStateStore stateStore;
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

    private ExecutorService pool;
    private String token;
    private long businessId;
    private String suffix;

    @BeforeEach
    void setUp() throws Exception {
        pool = Executors.newFixedThreadPool(10);
        suffix = UUID.randomUUID().toString().substring(0, 8);
        token = register().path("accessToken").asText();
        businessId = jdbc.queryForObject("select business_id from users where email = ?", Long.class,
                "conc-" + suffix + "@example.com");
    }

    @AfterEach
    void tearDown() {
        RepositoryHook.current = null;
        pool.shutdownNow();
    }

    // ============ Casos secuenciales (base) ============

    @Test
    void deletesCustomerWithoutConversations() throws Exception {
        long customerId = createCustomer("Ana", phone(1), token);

        assertThat(permanentDelete(customerId, token)).isEqualTo(200);

        assertThat(count("customers", customerId)).isZero();
        assertNoOrphans(businessId);
    }

    @Test
    void deletesCustomerWithConversationKeepsHistoryAndLeavesNoOrphans() throws Exception {
        long customerId = createCustomer("Ana", phone(1), token);
        conversationMessageService.recordInbound(businessId, phone(1), null, "hola");
        conversationMessageService.recordOutbound(businessId, phone(1), null, "buenas");
        assertThat(linkedMessages(phone(1), customerId)).isEqualTo(2);

        assertThat(permanentDelete(customerId, token)).isEqualTo(200);

        assertThat(messagesOf(phone(1))).isEqualTo(2);
        assertThat(conversationsOf(phone(1))).isEqualTo(1);
        assertThat(linkedMessages(phone(1), customerId)).isZero();
        assertNoOrphans(businessId);
    }

    @Test
    void normalFlowStillLinksKnownCustomersAndLeavesUnknownOnesUnlinked() throws Exception {
        long customerId = createCustomer("Ana", phone(1), token);

        conversationMessageService.recordInbound(businessId, phone(1), null, "hola");
        conversationMessageService.recordInbound(businessId, phone(9), null, "hola");

        assertThat(linkedMessages(phone(1), customerId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from conversations where business_id = ? "
                + "and sender_phone = ? and customer_id is null", Integer.class, businessId, phone(9))).isEqualTo(1);
    }

    // ============ Entrelazados forzados ============

    /** El bot toma su bloqueo primero; la eliminación debe esperar y luego desvincular lo que el bot confirmó. */
    @Test
    void botLinkStartedBeforeDeletionIsCommittedThenUnlinkedByTheDeletion() throws Exception {
        long customerId = createCustomer("Ana", phone(1), token);
        CountDownLatch botHoldsLock = new CountDownLatch(1);
        CountDownLatch letBotCommit = new CountDownLatch(1);
        pauseOnce("findByIdAndBusinessIdForShare", customerId, botHoldsLock, letBotCommit);

        Future<?> bot = pool.submit(() -> conversationMessageService.recordInbound(
                businessId, phone(1), null, "hola"));
        await(botHoldsLock);
        Future<Integer> deletion = pool.submit(() -> permanentDelete(customerId, token));

        assertStillBlocked(deletion);
        letBotCommit.countDown();
        bot.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThat(deletion.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(200);
        assertThat(messagesOf(phone(1))).isEqualTo(1);
        assertThat(linkedMessages(phone(1), customerId)).isZero();
        assertNoOrphans(businessId);
    }

    /** La eliminación toma su bloqueo primero con la conversación ya vinculada: el bot no debe copiar el ID. */
    @Test
    void deletionStartedBeforeBotWriteWithAlreadyLinkedConversationNeverWritesTheOldId() throws Exception {
        long customerId = createCustomer("Ana", phone(1), token);
        conversationMessageService.recordInbound(businessId, phone(1), null, "previo");
        assertThat(linkedMessages(phone(1), customerId)).isEqualTo(1);

        runDeletionFirstThenBotWrite(customerId, phone(1));

        assertThat(messagesOf(phone(1))).isEqualTo(2);
        assertThat(linkedMessages(phone(1), customerId)).isZero();
        assertThat(conversationRepository.findByBusinessIdAndSenderPhone(businessId, phone(1)).orElseThrow()
                .getCustomerId()).isNull();
        assertNoOrphans(businessId);
    }

    /** Conversación sin vincular: el bot encuentra al cliente activo, pero la eliminación ya tiene el bloqueo. */
    @Test
    void deletionStartedBeforeBotLinkOfUnlinkedConversationLeavesItUnlinked() throws Exception {
        long customerId = createCustomer("Ana", phone(1), token);
        conversation(businessId, null, phone(1));

        runDeletionFirstThenBotWrite(customerId, phone(1));

        assertThat(messagesOf(phone(1))).isEqualTo(1);
        assertThat(conversationRepository.findByBusinessIdAndSenderPhone(businessId, phone(1)).orElseThrow()
                .getCustomerId()).isNull();
        assertNoOrphans(businessId);
    }

    private void runDeletionFirstThenBotWrite(long customerId, String phone) throws Exception {
        CountDownLatch deletionHoldsLock = new CountDownLatch(1);
        CountDownLatch letDeletionCommit = new CountDownLatch(1);
        pauseOnce("findByIdAndBusinessIdForUpdate", customerId, deletionHoldsLock, letDeletionCommit);

        Future<Integer> deletion = pool.submit(() -> permanentDelete(customerId, token));
        await(deletionHoldsLock);
        Future<?> bot = pool.submit(() -> conversationMessageService.recordInbound(
                businessId, phone, null, "mientras se elimina"));

        assertStillBlocked(bot);
        letDeletionCommit.countDown();

        assertThat(deletion.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(200);
        bot.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(count("customers", customerId)).isZero();
    }

    @Test
    void stateSaveHoldingTheCustomerLockMakesDeletionWaitAndThenClearsTheState() throws Exception {
        long customerId = createCustomer("Ana", phone(1), token);
        ConversationState state = stateStore.loadOrCreate(businessId, phone(1));
        state.setCustomerId(customerId);
        stateStore.save(state);
        CountDownLatch saveHoldsLock = new CountDownLatch(1);
        CountDownLatch letSaveCommit = new CountDownLatch(1);
        pauseOnce("findByIdAndBusinessIdForShare", customerId, saveHoldsLock, letSaveCommit);

        Future<?> save = pool.submit(() -> stateStore.save(state));
        await(saveHoldsLock);
        Future<Integer> deletion = pool.submit(() -> permanentDelete(customerId, token));

        assertStillBlocked(deletion);
        letSaveCommit.countDown();
        save.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThat(deletion.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from conversation_states where business_id = ? "
                + "and customer_id = ?", Integer.class, businessId, customerId)).isZero();
        assertNoOrphans(businessId);
    }

    /** El estado se cargó antes, el cliente se borró durante la llamada a OpenAI y recién ahora se guarda. */
    @Test
    void staleStateSavedAfterDeletionDropsTheOldIdAndKeepsTheBotAlive() throws Exception {
        long customerId = createCustomer("Ana", phone(1), token);
        ConversationState state = stateStore.loadOrCreate(businessId, phone(1));
        state.setCustomerId(customerId);
        stateStore.save(state);
        ConversationState loadedBeforeDeletion = stateStore.loadOrCreate(businessId, phone(1));
        assertThat(loadedBeforeDeletion.getCustomerId()).isEqualTo(customerId);

        assertThat(permanentDelete(customerId, token)).isEqualTo(200);
        stateStore.save(loadedBeforeDeletion); // no debe lanzar ni resucitar la referencia

        ConversationState reloaded = stateRepository.findByBusinessIdAndCustomerPhone(businessId, phone(1))
                .orElseThrow();
        assertThat(reloaded.getCustomerId()).isNull();
        assertNoOrphans(businessId);
    }

    /** Mientras una eliminación sostiene su bloqueo, el bot de otros clientes y de otros negocios no espera. */
    @Test
    void inFlightDeletionDoesNotBlockOtherCustomersOrOtherBusinesses() throws Exception {
        long doomedId = createCustomer("Ana", phone(1), token);
        long otherCustomerId = createCustomer("Luis", phone(2), token);
        String otherToken = registerOtherBusiness();
        long otherBusinessId = jdbc.queryForObject("select business_id from users where email = ?", Long.class,
                "other-" + suffix + "@example.com");
        long foreignCustomerId = createCustomer("Eva", phone(3), otherToken);
        conversationMessageService.recordInbound(businessId, phone(2), null, "previo");

        CountDownLatch deletionHoldsLock = new CountDownLatch(1);
        CountDownLatch letDeletionCommit = new CountDownLatch(1);
        pauseOnce("findByIdAndBusinessIdForUpdate", doomedId, deletionHoldsLock, letDeletionCommit);
        Future<Integer> deletion = pool.submit(() -> permanentDelete(doomedId, token));
        await(deletionHoldsLock);

        Future<?> sameBusinessOtherCustomer = pool.submit(() -> conversationMessageService.recordInbound(
                businessId, phone(2), null, "no debe esperar"));
        Future<?> otherBusiness = pool.submit(() -> conversationMessageService.recordInbound(
                otherBusinessId, phone(3), null, "tampoco"));
        sameBusinessOtherCustomer.get(3, TimeUnit.SECONDS);
        otherBusiness.get(3, TimeUnit.SECONDS);
        assertThat(deletion.isDone()).isFalse();

        letDeletionCommit.countDown();
        assertThat(deletion.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(200);

        assertThat(linkedMessages(phone(2), otherCustomerId)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from conversation_messages where business_id = ? "
                + "and customer_id = ?", Integer.class, otherBusinessId, foreignCustomerId)).isEqualTo(1);
        assertNoOrphans(businessId);
        assertNoOrphans(otherBusinessId);
    }

    /**
     * Cambiar el modo/archivar una conversación cargada antes del borrado no debe reescribir el customer_id
     * viejo (por eso Conversation usa @DynamicUpdate).
     */
    @Test
    void staleConversationUpdateDoesNotResurrectTheDeletedCustomerReference() throws Exception {
        long customerId = createCustomer("Ana", phone(1), token);
        conversationMessageService.recordInbound(businessId, phone(1), null, "hola");
        long conversationId = conversationRepository.findByBusinessIdAndSenderPhone(businessId, phone(1))
                .orElseThrow().getId();

        transactionTemplate.executeWithoutResult(txStatus -> {
            Conversation loaded = conversationRepository.findById(conversationId).orElseThrow();
            assertThat(loaded.getCustomerId()).isEqualTo(customerId);
            try {
                assertThat(pool.submit(() -> permanentDelete(customerId, token)).get(WAIT_SECONDS, TimeUnit.SECONDS))
                        .isEqualTo(200);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
            loaded.setMode(ConversationMode.HUMAN);
        });

        Conversation reloaded = conversationRepository.findById(conversationId).orElseThrow();
        assertThat(reloaded.getMode()).isEqualTo(ConversationMode.HUMAN);
        assertThat(reloaded.getCustomerId()).isNull();
        assertNoOrphans(businessId);
    }

    /** El cliente borrado que vuelve a escribir se crea de nuevo; el resolver no resucita la fila borrada. */
    @Test
    void identificationBlockedByDeletionCreatesANewCustomerInsteadOfRevivingTheDeletedOne() throws Exception {
        long customerId = createCustomer("Ana", phone(1), token);
        Business business = businessRepository.findById(businessId).orElseThrow();
        CountDownLatch deletionHoldsLock = new CountDownLatch(1);
        CountDownLatch letDeletionCommit = new CountDownLatch(1);
        pauseOnce("findByIdAndBusinessIdForUpdate", customerId, deletionHoldsLock, letDeletionCommit);
        Future<Integer> deletion = pool.submit(() -> permanentDelete(customerId, token));
        await(deletionHoldsLock);

        Future<Customer> identification = pool.submit(
                () -> customerIdentityResolver.createFromName(business, phone(1), "Ana Gómez"));
        assertStillBlocked(identification);
        letDeletionCommit.countDown();

        assertThat(deletion.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(200);
        Customer recreated = identification.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(recreated.getId()).isNotEqualTo(customerId);
        assertThat(count("customers", customerId)).isZero();
        assertThat(count("customers", recreated.getId())).isEqualTo(1);
    }

    // ============ Estrés: sin deadlocks, sin huérfanos, historial intacto ============

    @Test
    void manyConcurrentBotWritesAgainstDeletionNeverDeadlockOrLeaveOrphans() throws Exception {
        long doomedId = createCustomer("Ana", phone(1), token);
        long survivorId = createCustomer("Luis", phone(2), token);
        conversationMessageService.recordInbound(businessId, phone(1), null, "semilla");
        conversationMessageService.recordInbound(businessId, phone(2), null, "semilla");
        ConversationState doomedState = stateStore.loadOrCreate(businessId, phone(1));
        doomedState.setCustomerId(doomedId);
        stateStore.save(doomedState);

        int perWriter = 15;
        int doomedWriters = 3;
        int survivorWriters = 2;
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger failures = new AtomicInteger();
        List<Future<?>> all = new ArrayList<>();
        for (int w = 0; w < doomedWriters; w++) {
            all.add(pool.submit(() -> repeat(start, failures, perWriter,
                    i -> conversationMessageService.recordInbound(businessId, phone(1), null, "d" + i))));
        }
        for (int w = 0; w < survivorWriters; w++) {
            all.add(pool.submit(() -> repeat(start, failures, perWriter,
                    i -> conversationMessageService.recordOutbound(businessId, phone(2), null, "s" + i))));
        }
        all.add(pool.submit(() -> repeat(start, failures, perWriter, i -> stateStore.save(doomedState))));
        Future<Integer> deletion = pool.submit(() -> {
            start.await();
            Thread.sleep(40);
            return permanentDelete(doomedId, token);
        });

        start.countDown();
        for (Future<?> future : all) {
            future.get(WAIT_SECONDS * 2, TimeUnit.SECONDS); // un deadlock se manifestaría como timeout
        }
        assertThat(deletion.get(WAIT_SECONDS * 2, TimeUnit.SECONDS)).isEqualTo(200);

        assertThat(failures.get()).as("escrituras del bot que fallaron").isZero();
        assertThat(count("customers", doomedId)).isZero();
        assertThat(messagesOf(phone(1))).isEqualTo(1 + doomedWriters * perWriter);
        assertThat(messagesOf(phone(2))).isEqualTo(1 + survivorWriters * perWriter);
        assertThat(linkedMessages(phone(2), survivorId)).isEqualTo(1 + survivorWriters * perWriter);
        assertNoOrphans(businessId);
    }

    // ============ Helpers ============

    private void repeat(CountDownLatch start, AtomicInteger failures, int times, java.util.function.IntConsumer body) {
        try {
            start.await();
            for (int i = 0; i < times; i++) {
                try {
                    body.accept(i);
                } catch (RuntimeException ex) {
                    failures.incrementAndGet();
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Pausa la PRIMERA llamada que coincida con {@code methodName} y el id de cliente dado, justo después de que
     * el repositorio real ya tomó su bloqueo (la transacción del llamador sigue abierta y lo conserva) y hasta
     * que la prueba libere {@code release}. Se usa un BeanPostProcessor y no un spy de Mockito porque este
     * último no puede invocar el método real de un repositorio Spring Data (interfaz con proxy).
     */
    private void pauseOnce(String methodName, long customerId, CountDownLatch reached, CountDownLatch release) {
        AtomicBoolean first = new AtomicBoolean(true);
        RepositoryHook.current = (name, args) -> {
            if (name.equals(methodName) && args != null && args.length == 2
                    && args[0].equals(customerId) && args[1].equals(businessId) && first.getAndSet(false)) {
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

    /** Punto de enganche de pruebas: se ejecuta tras cada llamada real a {@link CustomerRepository}. */
    static final class RepositoryHook {
        static volatile BiConsumer<String, Object[]> current;
    }

    @TestConfiguration
    static class CustomerRepositoryHookConfig {
        @Bean
        static BeanPostProcessor customerRepositoryHook() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (!(bean instanceof CustomerRepository target)) {
                        return bean;
                    }
                    return Proxy.newProxyInstance(CustomerRepository.class.getClassLoader(),
                            new Class<?>[]{CustomerRepository.class}, (proxy, method, args) -> {
                                Object result;
                                try {
                                    result = method.invoke(target, args);
                                } catch (InvocationTargetException ex) {
                                    throw ex.getCause();
                                }
                                BiConsumer<String, Object[]> hook = RepositoryHook.current;
                                if (hook != null) {
                                    hook.accept(method.getName(), args);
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
            throw new AssertionError("la operación debía estar esperando el bloqueo del cliente");
        } catch (TimeoutException expected) {
            // correcto: sigue esperando
        }
    }

    private void assertNoOrphans(long business) {
        assertThat(jdbc.queryForObject("select count(*) from conversations c where c.business_id = ? "
                + "and c.customer_id is not null and not exists (select 1 from customers x "
                + "where x.id = c.customer_id and x.business_id = c.business_id)", Integer.class, business))
                .as("conversations huérfanas").isZero();
        assertThat(jdbc.queryForObject("select count(*) from conversation_messages m where m.business_id = ? "
                + "and m.customer_id is not null and not exists (select 1 from customers x "
                + "where x.id = m.customer_id and x.business_id = m.business_id)", Integer.class, business))
                .as("mensajes huérfanos").isZero();
        assertThat(jdbc.queryForObject("select count(*) from conversation_states s where s.business_id = ? "
                + "and s.customer_id is not null and not exists (select 1 from customers x "
                + "where x.id = s.customer_id and x.business_id = s.business_id)", Integer.class, business))
                .as("estados huérfanos").isZero();
    }

    private int count(String table, long id) {
        return jdbc.queryForObject("select count(*) from " + table + " where id = ?", Integer.class, id);
    }

    private int messagesOf(String phone) {
        return jdbc.queryForObject("select count(*) from conversation_messages m join conversations c "
                + "on c.id = m.conversation_id where c.business_id = ? and c.sender_phone = ?",
                Integer.class, businessId, phone);
    }

    private int conversationsOf(String phone) {
        return jdbc.queryForObject("select count(*) from conversations where business_id = ? and sender_phone = ?",
                Integer.class, businessId, phone);
    }

    private int linkedMessages(String phone, long customerId) {
        return jdbc.queryForObject("select count(*) from conversation_messages m join conversations c "
                + "on c.id = m.conversation_id where c.business_id = ? and c.sender_phone = ? "
                + "and m.customer_id = ?", Integer.class, businessId, phone, customerId);
    }

    private String phone(int n) {
        return "+5959" + n + suffix;
    }

    private Conversation conversation(long business, Long customerId, String phone) {
        Conversation conversation = new Conversation();
        conversation.setBusinessId(business);
        conversation.setCustomerId(customerId);
        conversation.setSenderPhone(phone);
        conversation.setStartedAt(Instant.now());
        return conversationRepository.save(conversation);
    }

    private int permanentDelete(long customerId, String bearer) throws Exception {
        return mockMvc.perform(delete("/api/customers/" + customerId + "/permanent")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer))
                .andReturn().getResponse().getStatus();
    }

    private long createCustomer(String firstName, String phone, String bearer) throws Exception {
        CreateCustomerRequest request = new CreateCustomerRequest();
        request.setFirstName(firstName);
        request.setLastName("Gómez");
        request.setPhone(phone);
        String response = mockMvc.perform(post("/api/customers")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data").path("id").asLong();
    }

    private JsonNode register() throws Exception {
        return register("conc-" + suffix + "@example.com");
    }

    private String registerOtherBusiness() throws Exception {
        return register("other-" + suffix + "@example.com").path("accessToken").asText();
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
