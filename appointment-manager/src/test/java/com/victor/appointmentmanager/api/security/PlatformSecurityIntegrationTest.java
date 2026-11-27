package com.victor.appointmentmanager.api.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.victor.appointmentmanager.api.modules.users.entity.User;
import com.victor.appointmentmanager.api.modules.users.enums.UserRole;
import com.victor.appointmentmanager.api.modules.users.repository.UserRepository;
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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
class PlatformSecurityIntegrationTest {

    private static final String PASSWORD = "ContraseñaSegura123!";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository userRepository;
    @Autowired private BusinessRepository businessRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    private String suffix;
    private JsonNode owner;
    private String ownerToken;
    private String superAdminToken;

    @BeforeEach
    void setUp() throws Exception {
        suffix = UUID.randomUUID().toString();
        owner = register("owner-" + suffix + "@example.com");
        ownerToken = owner.path("accessToken").asText();

        Business avnex = new Business();
        avnex.setName("AVNEX-" + suffix);
        avnex.setTimezone("America/Asuncion");
        avnex = businessRepository.save(avnex);
        String email = "super-" + suffix + "@example.com";
        insertUser(email, UserRole.SUPER_ADMIN, avnex);
        superAdminToken = login(email);
    }

    @Test
    void superAdminCanAccessPlatformMe() throws Exception {
        mockMvc.perform(get("/api/platform/me").header(HttpHeaders.AUTHORIZATION, bearer(superAdminToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.email").value("super-" + suffix + "@example.com"))
                .andExpect(jsonPath("$.data.role").value("SUPER_ADMIN"))
                .andExpect(jsonPath("$.data.password").doesNotExist())
                .andExpect(jsonPath("$.data.currentSessionId").doesNotExist());
    }

    @Test
    void ownerGets403OnPlatform() throws Exception {
        mockMvc.perform(get("/api/platform/me").header(HttpHeaders.AUTHORIZATION, bearer(ownerToken)))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminGets403OnPlatform() throws Exception {
        mockMvc.perform(get("/api/platform/me").header(HttpHeaders.AUTHORIZATION, bearer(createAndLogin("ADMIN"))))
                .andExpect(status().isForbidden());
    }

    @Test
    void staffGets403OnPlatform() throws Exception {
        mockMvc.perform(get("/api/platform/me").header(HttpHeaders.AUTHORIZATION, bearer(createAndLogin("STAFF"))))
                .andExpect(status().isForbidden());
    }

    @Test
    void platformWithoutTokenReturns401() throws Exception {
        mockMvc.perform(get("/api/platform/me")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/platform/unknown")).andExpect(status().isUnauthorized());
    }

    @Test
    void superAdminGetsNoAutomaticAccessToOperationalOrOwnerEndpoints() throws Exception {
        for (String path : new String[]{"/api/users", "/api/customers", "/api/appointments", "/api/services",
                "/api/employees", "/api/conversations", "/api/dashboard/summary", "/api/settings/business",
                "/api/not-classified"}) {
            mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer(superAdminToken)))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void ownerKeepsUsingOwnEndpoints() throws Exception {
        mockMvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, bearer(ownerToken)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/services").header(HttpHeaders.AUTHORIZATION, bearer(ownerToken)))
                .andExpect(status().isOk());
    }

    @Test
    void cannotCreateSuperAdminThroughUsersEndpoint() throws Exception {
        String email = "escalate-" + suffix + "@example.com";
        mockMvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, bearer(ownerToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(userJson(email, "SUPER_ADMIN")))
                .andExpect(status().isBadRequest());
        assertThat(userRepository.existsByEmailIgnoreCase(email)).isFalse();
    }

    @Test
    void publicRegisterCannotAssignSuperAdmin() throws Exception {
        String email = "reg-" + suffix + "@example.com";
        String body = """
                {"ownerFirstName":"Ana","ownerLastName":"Gómez","email":"%s","password":"supersecret123",
                 "businessName":"Negocio X","businessPhone":"+595981000000","businessTimezone":"America/Asuncion","role":"SUPER_ADMIN"}
                """.formatted(email);
        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.user.role").value("OWNER"));
        assertThat(userRepository.findByEmailIgnoreCase(email).orElseThrow().getRole()).isEqualTo(UserRole.OWNER);
    }

    @Test
    void deactivatedBusinessCannotKeepOperatingWithPreviousJwt() throws Exception {
        mockMvc.perform(get("/api/services").header(HttpHeaders.AUTHORIZATION, bearer(ownerToken)))
                .andExpect(status().isOk());

        Business business = businessRepository.findById(owner.path("user").path("businessId").asLong()).orElseThrow();
        business.setActive(false);
        businessRepository.save(business);

        mockMvc.perform(get("/api/services").header(HttpHeaders.AUTHORIZATION, bearer(ownerToken)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("BUSINESS_DISABLED"));
        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, bearer(ownerToken)))
                .andExpect(status().isUnauthorized());
    }

    // ---------- helpers ----------

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private String userJson(String email, String role) {
        return """
                {"firstName":"Luis","lastName":"Gómez","email":"%s","password":"%s","role":"%s"}
                """.formatted(email, PASSWORD, role);
    }

    private JsonNode register(String email) throws Exception {
        String body = """
                {"ownerFirstName":"Ana","ownerLastName":"Gómez","email":"%s","password":"supersecret123",
                 "businessName":"Negocio %s","businessPhone":"+595981000000","businessTimezone":"America/Asuncion"}
                """.formatted(email, suffix);
        String response = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data");
    }

    private void insertUser(String email, UserRole role, Business business) {
        User user = new User();
        user.setFirstName("Test");
        user.setLastName("User");
        user.setEmail(email);
        user.setPassword(passwordEncoder.encode(PASSWORD));
        user.setRole(role);
        user.setBusiness(business);
        user.setActive(true);
        userRepository.save(user);
    }

    private String login(String email) throws Exception {
        String response = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data").path("accessToken").asText();
    }

    private String createAndLogin(String role) throws Exception {
        String email = role.toLowerCase() + "-" + UUID.randomUUID() + "@example.com";
        mockMvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, bearer(ownerToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(userJson(email, role)))
                .andExpect(status().isCreated());
        return login(email);
    }

}
