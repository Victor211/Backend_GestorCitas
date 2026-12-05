package com.victor.appointmentmanager.api.modules.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.springframework.test.web.servlet.ResultActions;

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
class PlatformBusinessCreateIntegrationTest {

    private static final String PASSWORD = "ContraseñaSegura123!";
    private static final String URL = "/api/platform/businesses";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository userRepository;
    @Autowired private BusinessRepository businessRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    private String suffix;
    private String superAdminToken;

    @BeforeEach
    void setUp() throws Exception {
        suffix = UUID.randomUUID().toString();
        Business avnex = new Business();
        avnex.setName("AVNEX-" + suffix);
        avnex.setTimezone("America/Asuncion");
        avnex = businessRepository.save(avnex);
        String email = "super-" + suffix + "@example.com";
        saveUser(email, UserRole.SUPER_ADMIN, avnex);
        superAdminToken = login(email, PASSWORD);
    }

    // ---------- Creación ----------

    @Test
    void superAdminCreatesBusinessAndOwner() throws Exception {
        String ownerEmail = "owner-" + suffix + "@example.com";

        String response = createBusiness(superAdminToken, body(ownerEmail, "America/Asuncion"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").isNumber())
                .andExpect(jsonPath("$.data.name").value("Negocio " + suffix))
                .andExpect(jsonPath("$.data.timezone").value("America/Asuncion"))
                .andExpect(jsonPath("$.data.businessType").value("APPOINTMENTS"))
                .andExpect(jsonPath("$.data.active").value(true))
                .andExpect(jsonPath("$.data.owner.email").value(ownerEmail))
                .andExpect(jsonPath("$.data.owner.role").value("OWNER"))
                .andExpect(jsonPath("$.data.owner.active").value(true))
                .andReturn().getResponse().getContentAsString();

        // Sin secretos ni sesión en la respuesta.
        assertThat(response).doesNotContain("password", "accessToken", "token", "currentSessionId", PASSWORD);

        long businessId = objectMapper.readTree(response).path("data").path("id").asLong();
        User owner = userRepository.findByEmailIgnoreCase(ownerEmail).orElseThrow();
        assertThat(owner.getRole()).isEqualTo(UserRole.OWNER);
        assertThat(owner.getBusiness().getId()).isEqualTo(businessId);
        // No se inició sesión como el nuevo OWNER.
        assertThat(owner.getCurrentSessionId()).isNull();
        // BCrypt, nunca texto plano.
        assertThat(owner.getPassword()).isNotEqualTo(PASSWORD).startsWith("$2");
        assertThat(passwordEncoder.matches(PASSWORD, owner.getPassword())).isTrue();
    }

    @Test
    void newOwnerCanLoginAndOperatesOnlyOnOwnBusiness() throws Exception {
        String ownerEmail = "owner2-" + suffix + "@example.com";
        long businessId = objectMapper.readTree(
                        createBusiness(superAdminToken, body(ownerEmail, "America/Asuncion"))
                                .andExpect(status().isCreated())
                                .andReturn().getResponse().getContentAsString())
                .path("data").path("id").asLong();

        String ownerToken = login(ownerEmail, PASSWORD);
        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("OWNER"))
                .andExpect(jsonPath("$.data.businessId").value(businessId));
        mockMvc.perform(get("/api/services").header(HttpHeaders.AUTHORIZATION, "Bearer " + ownerToken))
                .andExpect(status().isOk());
        // El nuevo OWNER no tiene acceso a la plataforma.
        mockMvc.perform(get("/api/platform/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + ownerToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void roleAndBusinessIdInTheBodyAreIgnored() throws Exception {
        String ownerEmail = "owner3-" + suffix + "@example.com";
        ObjectNode json = (ObjectNode) objectMapper.readTree(body(ownerEmail, "America/Asuncion"));
        json.put("businessId", 1L);
        ((ObjectNode) json.get("owner")).put("role", "SUPER_ADMIN");
        ((ObjectNode) json.get("owner")).put("businessId", 1L);

        long businessId = objectMapper.readTree(
                        createBusiness(superAdminToken, json.toString())
                                .andExpect(status().isCreated())
                                .andExpect(jsonPath("$.data.owner.role").value("OWNER"))
                                .andReturn().getResponse().getContentAsString())
                .path("data").path("id").asLong();

        User owner = userRepository.findByEmailIgnoreCase(ownerEmail).orElseThrow();
        assertThat(owner.getRole()).isEqualTo(UserRole.OWNER);
        assertThat(owner.getBusiness().getId()).isEqualTo(businessId).isNotEqualTo(1L);
    }

    // ---------- Permisos ----------

    @Test
    void withoutTokenReturns401() throws Exception {
        createBusiness(null, body("anon-" + suffix + "@example.com", "America/Asuncion"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void ownerAdminAndStaffGet403AndNothingIsCreated() throws Exception {
        JsonNode owner = register("perm-owner-" + suffix + "@example.com");
        String ownerToken = owner.path("accessToken").asText();
        long before = businessRepository.count();

        for (String token : new String[]{ownerToken, createAndLogin(ownerToken, "ADMIN"),
                createAndLogin(ownerToken, "STAFF")}) {
            String email = "denied-" + UUID.randomUUID() + "@example.com";
            createBusiness(token, body(email, "America/Asuncion")).andExpect(status().isForbidden());
            assertThat(userRepository.existsByEmailIgnoreCase(email)).isFalse();
        }
        assertThat(businessRepository.count()).isEqualTo(before);
    }

    // ---------- Errores ----------

    @Test
    void duplicateEmailReturns409EvenWithDifferentCaseAndLeavesNoOrphanBusiness() throws Exception {
        String ownerEmail = "dup-" + suffix + "@example.com";
        createBusiness(superAdminToken, body(ownerEmail, "America/Asuncion")).andExpect(status().isCreated());
        long before = businessRepository.count();

        createBusiness(superAdminToken, body(ownerEmail.toUpperCase(), "America/Asuncion"))
                .andExpect(status().isConflict());
        assertThat(businessRepository.count()).isEqualTo(before);
    }

    @Test
    void emailAlreadyUsedByRegisteredOwnerReturns409() throws Exception {
        String email = "reg-dup-" + suffix + "@example.com";
        register(email);
        createBusiness(superAdminToken, body(email, "America/Asuncion")).andExpect(status().isConflict());
    }

    @Test
    void invalidTimezoneReturns400AndCreatesNothing() throws Exception {
        String ownerEmail = "tz-" + suffix + "@example.com";
        long before = businessRepository.count();

        createBusiness(superAdminToken, body(ownerEmail, "Mars/Olympus"))
                .andExpect(status().isBadRequest());
        assertThat(userRepository.existsByEmailIgnoreCase(ownerEmail)).isFalse();
        assertThat(businessRepository.count()).isEqualTo(before);
    }

    @Test
    void missingOrInvalidFieldsReturn400() throws Exception {
        long before = businessRepository.count();
        String email = "bad-" + suffix + "@example.com";

        createBusiness(superAdminToken, "{}").andExpect(status().isBadRequest());
        createBusiness(superAdminToken, "{\"business\":{\"name\":\"X\"}}").andExpect(status().isBadRequest());

        ObjectNode noName = (ObjectNode) objectMapper.readTree(body(email, "America/Asuncion"));
        ((ObjectNode) noName.get("business")).put("name", " ");
        createBusiness(superAdminToken, noName.toString()).andExpect(status().isBadRequest());

        ObjectNode badEmail = (ObjectNode) objectMapper.readTree(body(email, "America/Asuncion"));
        ((ObjectNode) badEmail.get("owner")).put("email", "no-es-un-email");
        createBusiness(superAdminToken, badEmail.toString()).andExpect(status().isBadRequest());

        ObjectNode shortPassword = (ObjectNode) objectMapper.readTree(body(email, "America/Asuncion"));
        ((ObjectNode) shortPassword.get("owner")).put("password", "corta");
        createBusiness(superAdminToken, shortPassword.toString()).andExpect(status().isBadRequest());

        // 40 caracteres de 2 bytes = 80 bytes (< 72 caracteres pero > 72 bytes).
        ObjectNode longBytes = (ObjectNode) objectMapper.readTree(body(email, "America/Asuncion"));
        ((ObjectNode) longBytes.get("owner")).put("password", "ñ".repeat(40));
        createBusiness(superAdminToken, longBytes.toString()).andExpect(status().isBadRequest());

        assertThat(businessRepository.count()).isEqualTo(before);
        assertThat(userRepository.existsByEmailIgnoreCase(email)).isFalse();
    }

    // ---------- helpers ----------

    private ResultActions createBusiness(String token, String json) throws Exception {
        var builder = post(URL).contentType(MediaType.APPLICATION_JSON).content(json);
        if (token != null) {
            builder.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        return mockMvc.perform(builder);
    }

    private String body(String ownerEmail, String timezone) {
        return """
                {"business":{"name":"Negocio %s","phone":"+595981000000","email":"contacto@example.com",
                             "address":"Av. Principal 123","timezone":"%s"},
                 "owner":{"firstName":"Ana","lastName":"Gómez","email":"%s","password":"%s"}}
                """.formatted(suffix, timezone, ownerEmail, PASSWORD);
    }

    private JsonNode register(String email) throws Exception {
        String json = """
                {"ownerFirstName":"Ana","ownerLastName":"Gómez","email":"%s","password":"supersecret123",
                 "businessName":"Registro %s","businessPhone":"+595981000000","businessTimezone":"America/Asuncion"}
                """.formatted(email, UUID.randomUUID());
        String response = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data");
    }

    private void saveUser(String email, UserRole role, Business business) {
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

    private String login(String email, String password) throws Exception {
        String response = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data").path("accessToken").asText();
    }

    private String createAndLogin(String ownerToken, String role) throws Exception {
        String email = role.toLowerCase() + "-" + UUID.randomUUID() + "@example.com";
        mockMvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ownerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"firstName\":\"Luis\",\"lastName\":\"Gómez\",\"email\":\"" + email
                                + "\",\"password\":\"" + PASSWORD + "\",\"role\":\"" + role + "\"}"))
                .andExpect(status().isCreated());
        return login(email, PASSWORD);
    }

}
