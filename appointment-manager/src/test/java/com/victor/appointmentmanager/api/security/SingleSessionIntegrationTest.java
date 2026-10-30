package com.victor.appointmentmanager.api.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.victor.appointmentmanager.api.modules.auth.dto.request.LoginRequest;
import com.victor.appointmentmanager.api.modules.auth.dto.request.RegisterRequest;
import com.victor.appointmentmanager.api.modules.users.repository.UserRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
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

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** GS-AUTH-002: una sola sesión válida por usuario; el último inicio de sesión gana. */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.jwt.secret=" + SingleSessionIntegrationTest.SECRET,
        "app.jwt.expiration=3600000",
        "app.openai.api-key=test-key",
        "app.whatsapp.access-token=test-access-token",
        "app.whatsapp.verify-token=test-verify-token",
        "app.whatsapp.app-secret=test-app-secret",
        "app.whatsapp.graph-api-version=v21.0",
        "app.whatsapp.base-url=https://graph.example.com"
})
class SingleSessionIntegrationTest {

    static final String SECRET = "test-only-dummy-secret-never-used-in-production-0123456789";
    private static final String PASSWORD = "ContraseñaSegura123!";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtService jwtService;

    private String suffix;
    private String ownerEmail;
    private String registerToken;
    private long ownerId;

    @BeforeEach
    void setUp() throws Exception {
        suffix = UUID.randomUUID().toString();
        ownerEmail = "owner-" + suffix + "@example.com";
        JsonNode registered = register(ownerEmail, "Negocio " + suffix);
        registerToken = registered.path("accessToken").asText();
        ownerId = registered.path("user").path("id").asLong();
    }

    // ---------- Registro y login ----------

    @Test
    void registerIssuesAJwtWhoseSidMatchesTheStoredSession() throws Exception {
        String sid = jwtService.extractSessionId(registerToken).orElseThrow();

        assertThat(storedSid(ownerId)).isEqualTo(sid);
        assertThat(UUID.fromString(sid)).isNotNull();
        me(registerToken).andExpect(status().isOk()).andExpect(jsonPath("$.data.email").value(ownerEmail));
    }

    @Test
    void loginGeneratesASid() throws Exception {
        String token = loginToken(ownerEmail);

        String sid = jwtService.extractSessionId(token).orElseThrow();
        assertThat(storedSid(ownerId)).isEqualTo(sid);
    }

    @Test
    void secondLoginGeneratesADifferentSidAndInvalidatesThePreviousJwt() throws Exception {
        String tokenA = loginToken(ownerEmail);
        String tokenB = loginToken(ownerEmail);

        assertThat(jwtService.extractSessionId(tokenA)).isNotEqualTo(jwtService.extractSessionId(tokenB));

        // El JWT del registro y el del primer login quedaron reemplazados.
        me(registerToken).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SESSION_REPLACED"));
        me(tokenA).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SESSION_REPLACED"));
        me(tokenB).andExpect(status().isOk());
    }

    @Test
    void sessionReplacedResponseUsesTheStandardErrorFormatWithoutLeakingTheSid() throws Exception {
        String tokenA = loginToken(ownerEmail);
        String tokenB = loginToken(ownerEmail);

        String body = me(tokenA).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.path").value("/api/auth/me"))
                .andExpect(jsonPath("$.code").value("SESSION_REPLACED"))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain(jwtService.extractSessionId(tokenA).orElseThrow());
        assertThat(body).doesNotContain(jwtService.extractSessionId(tokenB).orElseThrow());
    }

    @Test
    void sessionIdIsNeverExposedInResponses() throws Exception {
        String sid = jwtService.extractSessionId(registerToken).orElseThrow();

        String meBody = me(registerToken).andReturn().getResponse().getContentAsString();
        String usersBody = getWith("/api/users", registerToken)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(meBody).doesNotContain(sid).doesNotContainIgnoringCase("currentSessionId");
        assertThat(usersBody).doesNotContain(sid).doesNotContainIgnoringCase("currentSessionId");

        // El login devuelve el JWT (que lleva el sid cifrado en base64), pero no el sid ni el campo en claro.
        String loginBody = postLogin(ownerEmail, "supersecret123").andReturn().getResponse().getContentAsString();
        String newSid = storedSid(ownerId);
        assertThat(loginBody).doesNotContain(newSid).doesNotContainIgnoringCase("currentSessionId");
    }

    @Test
    void differentUsersCanBeLoggedInSimultaneously() throws Exception {
        String adminEmail = "admin-" + suffix + "@example.com";
        long adminId = createUserAndGetId(adminEmail, "ADMIN");
        String ownerToken = loginToken(ownerEmail);
        String adminToken = loginToken(adminEmail, PASSWORD);

        me(ownerToken).andExpect(status().isOk());
        me(adminToken).andExpect(status().isOk());
        assertThat(storedSid(adminId)).isNotEqualTo(storedSid(ownerId));
    }

    // ---------- Token inválido / expirado / sin sid ----------

    @Test
    void jwtWithoutSidIsRejected() throws Exception {
        String legacy = Jwts.builder()
                .subject(String.valueOf(ownerId))
                .issuedAt(new Date())
                .expiration(Date.from(Instant.now().plusSeconds(3600)))
                .signWith(key())
                .compact();

        me(legacy).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("TOKEN_INVALID"));
    }

    @Test
    void expiredJwtIsStillRejected() throws Exception {
        Instant past = Instant.now().minusSeconds(3600);
        String expired = Jwts.builder()
                .subject(String.valueOf(ownerId))
                .claim("sid", storedSid(ownerId))
                .issuedAt(Date.from(past.minusSeconds(60)))
                .expiration(Date.from(past))
                .signWith(key())
                .compact();

        me(expired).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("TOKEN_EXPIRED"));
    }

    @Test
    void garbageTokenIsInvalidAndMissingTokenIsUnauthenticated() throws Exception {
        me("not-a-jwt").andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("TOKEN_INVALID"));
        mockMvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    // ---------- Logout ----------

    @Test
    void logoutInvalidatesTheCurrentJwt() throws Exception {
        String token = loginToken(ownerEmail);

        logout(token).andExpect(status().isNoContent());

        assertThat(storedSid(ownerId)).isNull();
        me(token).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SESSION_REPLACED"));
    }

    @Test
    void logoutRequiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/auth/logout")).andExpect(status().isUnauthorized());
    }

    @Test
    void logoutWithAReplacedSessionIsRejectedAndDoesNotAffectTheNewSession() throws Exception {
        String tokenA = loginToken(ownerEmail);
        String tokenB = loginToken(ownerEmail);

        logout(tokenA).andExpect(status().isUnauthorized());

        me(tokenB).andExpect(status().isOk());
    }

    @Test
    void lateLogoutOfAnOldSidNeverClearsANewerSession() {
        String currentSid = jwtService.extractSessionId(registerToken).orElseThrow();

        int affected = userRepository.endSession(ownerId, UUID.randomUUID().toString());

        assertThat(affected).isZero();
        assertThat(storedSid(ownerId)).isEqualTo(currentSid);
        assertThat(userRepository.endSession(ownerId, currentSid)).isEqualTo(1);
        assertThat(storedSid(ownerId)).isNull();
    }

    // ---------- Concurrencia ----------

    @Test
    void concurrentLoginsLeaveExactlyOneValidSession() throws Exception {
        int attempts = 8;
        ExecutorService pool = Executors.newFixedThreadPool(attempts);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < attempts; i++) {
            Callable<String> task = () -> {
                start.await();
                return loginToken(ownerEmail);
            };
            futures.add(pool.submit(task));
        }
        start.countDown();
        List<String> tokens = new ArrayList<>();
        for (Future<String> future : futures) {
            tokens.add(future.get());
        }
        pool.shutdown();

        int valid = 0;
        for (String token : tokens) {
            int httpStatus = me(token).andReturn().getResponse().getStatus();
            if (httpStatus == 200) {
                valid++;
            } else {
                assertThat(httpStatus).isEqualTo(401);
            }
        }
        assertThat(valid).isEqualTo(1);
        assertThat(tokens.stream().map(t -> jwtService.extractSessionId(t).orElseThrow()).distinct()).hasSize(attempts);
    }

    // ---------- Desactivación / reactivación ----------

    @Test
    void deactivatedUserLosesAccessAndSessionIsCleared() throws Exception {
        String email = "admin-" + suffix + "@example.com";
        long adminId = createUserAndGetId(email, "ADMIN");
        String adminToken = loginToken(email, PASSWORD);
        me(adminToken).andExpect(status().isOk());

        patchStatus(registerToken, adminId, false).andExpect(status().isOk());

        assertThat(storedSid(adminId)).isNull();
        me(adminToken).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("USER_DISABLED"));
        postLogin(email, PASSWORD).andExpect(status().isUnauthorized());
    }

    @Test
    void reactivatedUserNeedsANewLogin() throws Exception {
        String email = "staff-" + suffix + "@example.com";
        long staffId = createUserAndGetId(email, "STAFF");
        String oldToken = loginToken(email, PASSWORD);

        patchStatus(registerToken, staffId, false).andExpect(status().isOk());
        patchStatus(registerToken, staffId, true).andExpect(status().isOk());

        assertThat(storedSid(staffId)).isNull();
        me(oldToken).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SESSION_REPLACED"));
        String newToken = loginToken(email, PASSWORD);
        me(newToken).andExpect(status().isOk());
    }

    @Test
    void activatingAnAlreadyActiveUserDoesNotKillItsSession() throws Exception {
        String email = "admin-" + suffix + "@example.com";
        long adminId = createUserAndGetId(email, "ADMIN");
        String adminToken = loginToken(email, PASSWORD);

        patchStatus(registerToken, adminId, true).andExpect(status().isOk());

        me(adminToken).andExpect(status().isOk());
    }

    // ---------- Roles, aislamiento y endpoints públicos ----------

    @Test
    void allRolesKeepTheirPermissionsAndCanLogOut() throws Exception {
        String adminEmail = "admin-" + suffix + "@example.com";
        String staffEmail = "staff-" + suffix + "@example.com";
        createUserAndGetId(adminEmail, "ADMIN");
        createUserAndGetId(staffEmail, "STAFF");
        String ownerToken = loginToken(ownerEmail);
        String adminToken = loginToken(adminEmail, PASSWORD);
        String staffToken = loginToken(staffEmail, PASSWORD);

        getWith("/api/users", ownerToken).andExpect(status().isOk());
        getWith("/api/users", adminToken).andExpect(status().isForbidden());
        getWith("/api/users", staffToken).andExpect(status().isForbidden());
        getWith("/api/customers", adminToken).andExpect(status().isOk());
        getWith("/api/customers", staffToken).andExpect(status().isForbidden());

        logout(adminToken).andExpect(status().isNoContent());
        logout(staffToken).andExpect(status().isNoContent());
        logout(ownerToken).andExpect(status().isNoContent());
    }

    @Test
    void sessionsAreIsolatedAcrossBusinesses() throws Exception {
        JsonNode other = register("other-" + suffix + "@example.com", "Otro " + suffix);
        String otherToken = other.path("accessToken").asText();

        loginToken(ownerEmail);

        me(registerToken).andExpect(status().isUnauthorized());
        me(otherToken).andExpect(status().isOk());
        getWith("/api/users", otherToken)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(1));
    }

    @Test
    void publicEndpointsStillWorkEvenWithAStaleToken() throws Exception {
        String stale = loginToken(ownerEmail);
        loginToken(ownerEmail);

        mockMvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + stale)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest(ownerEmail, "supersecret123"))))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/webhooks/whatsapp").header(HttpHeaders.AUTHORIZATION, "Bearer " + stale))
                .andExpect(status().is(org.hamcrest.Matchers.not(401)));
    }

    // ---------- Helpers ----------

    private SecretKey key() {
        return Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
    }

    private String storedSid(long userId) {
        return userRepository.findById(userId).orElseThrow().getCurrentSessionId();
    }

    private JsonNode register(String email, String businessName) throws Exception {
        RegisterRequest request = new RegisterRequest();
        request.setOwnerFirstName("Ana");
        request.setOwnerLastName("Gómez");
        request.setEmail(email);
        request.setPassword("supersecret123");
        request.setBusinessName(businessName);
        request.setBusinessPhone("+595981000000");
        request.setBusinessTimezone("America/Asuncion");

        String response = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data");
    }

    private LoginRequest loginRequest(String email, String password) {
        LoginRequest login = new LoginRequest();
        login.setEmail(email);
        login.setPassword(password);
        return login;
    }

    private ResultActions postLogin(String email, String password) throws Exception {
        return mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(loginRequest(email, password))));
    }

    private String loginToken(String email) throws Exception {
        return loginToken(email, "supersecret123");
    }

    private String loginToken(String email, String password) throws Exception {
        String body = postLogin(email, password).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).path("data").path("accessToken").asText();
    }

    private ResultActions me(String token) throws Exception {
        return getWith("/api/auth/me", token);
    }

    private ResultActions getWith(String path, String token) throws Exception {
        return mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    private ResultActions logout(String token) throws Exception {
        return mockMvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    private long createUserAndGetId(String email, String role) throws Exception {
        String json = objectMapper.createObjectNode()
                .put("firstName", "Luis").put("lastName", "Gómez")
                .put("email", email).put("password", PASSWORD).put("role", role).toString();
        String response = mockMvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + registerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data").path("id").asLong();
    }

    private ResultActions patchStatus(String token, long userId, boolean active) throws Exception {
        return mockMvc.perform(patch("/api/users/" + userId + "/status")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.createObjectNode().put("active", active).toString()));
    }

}
