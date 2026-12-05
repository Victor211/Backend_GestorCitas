package com.victor.appointmentmanager.api.modules.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.victor.appointmentmanager.api.modules.users.entity.User;
import com.victor.appointmentmanager.api.modules.users.enums.UserRole;
import com.victor.appointmentmanager.api.modules.users.repository.UserRepository;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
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
class PlatformBusinessListIntegrationTest {

    private static final String PASSWORD = "ContraseñaSegura123!";
    private static final String URL = "/api/platform/businesses";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository userRepository;
    @Autowired private BusinessRepository businessRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private EntityManagerFactory entityManagerFactory;

    private String suffix;
    private Business avnex;
    private String superAdminToken;

    @BeforeEach
    void setUp() throws Exception {
        suffix = UUID.randomUUID().toString();
        avnex = new Business();
        avnex.setName("AVNEX-" + suffix);
        avnex.setTimezone("America/Asuncion");
        avnex = businessRepository.save(avnex);
        String email = "super-" + suffix + "@example.com";
        saveUser(email, "Super", "Admin", UserRole.SUPER_ADMIN, avnex);
        superAdminToken = login(email);
    }

    // ---------- Consulta ----------

    @Test
    void listsInternalBusinessWithEmptyOwnersAndRegularBusinessWithItsOwner() throws Exception {
        long businessId = createBusiness("uno", "owner-uno-" + suffix + "@example.com");

        JsonNode internal = findItem(avnex.getId());
        assertThat(internal.path("name").asText()).isEqualTo("AVNEX-" + suffix);
        assertThat(internal.path("active").asBoolean()).isTrue();
        assertThat(internal.path("createdAt").asText()).isNotBlank();
        // El SUPER_ADMIN no es un OWNER: el negocio interno no tiene propietarios.
        assertThat(internal.path("owners").isArray()).isTrue();
        assertThat(internal.path("owners")).isEmpty();

        JsonNode item = findItem(businessId);
        assertThat(item.path("name").asText()).isEqualTo("Negocio uno " + suffix);
        assertThat(item.path("businessType").asText()).isEqualTo("APPOINTMENTS");
        assertThat(item.path("owners")).hasSize(1);
        JsonNode owner = item.path("owners").get(0);
        assertThat(owner.path("firstName").asText()).isEqualTo("Ana");
        assertThat(owner.path("lastName").asText()).isEqualTo("Gómez");
        assertThat(owner.path("email").asText()).isEqualTo("owner-uno-" + suffix + "@example.com");
        assertThat(owner.path("active").asBoolean()).isTrue();
    }

    @Test
    void businessWithSeveralOwnersReturnsAllOfThemAndIgnoresOtherRoles() throws Exception {
        long businessId = createBusiness("multi", "owner-multi-" + suffix + "@example.com");
        Business business = businessRepository.findById(businessId).orElseThrow();
        saveUser("owner-multi-2-" + suffix + "@example.com", "Beto", "Zárate", UserRole.OWNER, business);
        saveUser("admin-multi-" + suffix + "@example.com", "Admin", "Interno", UserRole.ADMIN, business);
        saveUser("staff-multi-" + suffix + "@example.com", "Staff", "Interno", UserRole.STAFF, business);

        JsonNode owners = findItem(businessId).path("owners");

        assertThat(owners).hasSize(2);
        assertThat(owners.findValuesAsText("email")).containsExactlyInAnyOrder(
                "owner-multi-" + suffix + "@example.com", "owner-multi-2-" + suffix + "@example.com");
    }

    @Test
    void inactiveBusinessIsListedWithActiveFalse() throws Exception {
        long businessId = createBusiness("inactivo", "owner-inactivo-" + suffix + "@example.com");
        Business business = businessRepository.findById(businessId).orElseThrow();
        business.setActive(false);
        businessRepository.save(business);

        assertThat(findItem(businessId).path("active").asBoolean()).isFalse();
    }

    @Test
    void responseNeverExposesSecrets() throws Exception {
        createBusiness("secretos", "owner-secretos-" + suffix + "@example.com");

        String raw = getAs(URL + "?size=100", superAdminToken).andReturn().getResponse().getContentAsString();

        assertThat(raw).doesNotContain("password", "currentSessionId", "accessToken", "$2a$", "$2b$", PASSWORD);
    }

    // ---------- Paginación ----------

    @Test
    void paginatesAndCapsPageSize() throws Exception {
        createBusiness("pag1", "owner-pag1-" + suffix + "@example.com");
        createBusiness("pag2", "owner-pag2-" + suffix + "@example.com");

        JsonNode page = json(getAs(URL + "?page=0&size=1", superAdminToken));
        assertThat(page.path("data").path("content")).hasSize(1);
        assertThat(page.path("data").path("totalElements").asLong()).isGreaterThanOrEqualTo(3);
        assertThat(page.path("data").path("size").asInt()).isEqualTo(1);

        JsonNode capped = json(getAs(URL + "?size=100000", superAdminToken));
        assertThat(capped.path("data").path("size").asInt()).isEqualTo(100);
    }

    @Test
    void clientSortParameterIsIgnored() throws Exception {
        createBusiness("sort", "owner-sort-" + suffix + "@example.com");

        getAs(URL + "?sort=password,desc", superAdminToken).andExpect(status().isOk());
        getAs(URL + "?sort=noExiste", superAdminToken).andExpect(status().isOk());
    }

    @Test
    void ownersAreLoadedWithoutNPlusOneQueries() throws Exception {
        for (int i = 0; i < 6; i++) {
            createBusiness("n1-" + i, "owner-n1-" + i + "-" + suffix + "@example.com");
        }
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        try {
            getAs(URL + "?size=1", superAdminToken).andExpect(status().isOk());   // calienta
            stats.clear();
            getAs(URL + "?size=1", superAdminToken).andExpect(status().isOk());
            long statementsForOne = stats.getPrepareStatementCount();

            stats.clear();
            getAs(URL + "?size=100", superAdminToken).andExpect(status().isOk());
            long statementsForMany = stats.getPrepareStatementCount();

            // Mismo número de sentencias con 1 negocio que con muchos: no crece con la cantidad de negocios.
            assertThat(statementsForMany).isEqualTo(statementsForOne);
        } finally {
            stats.setStatisticsEnabled(false);
        }
    }

    // ---------- Permisos ----------

    @Test
    void withoutTokenReturns401() throws Exception {
        mockMvc.perform(get(URL)).andExpect(status().isUnauthorized());
    }

    @Test
    void ownerAdminAndStaffGet403() throws Exception {
        String ownerEmail = "perm-owner-" + suffix + "@example.com";
        createBusiness("perm", ownerEmail);
        String ownerToken = login(ownerEmail);

        getAs(URL, ownerToken).andExpect(status().isForbidden());
        getAs(URL, createAndLogin(ownerToken, "ADMIN")).andExpect(status().isForbidden());
        getAs(URL, createAndLogin(ownerToken, "STAFF")).andExpect(status().isForbidden());
    }

    // ---------- helpers ----------

    private org.springframework.test.web.servlet.ResultActions getAs(String url, String token) throws Exception {
        return mockMvc.perform(get(url).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    private JsonNode json(org.springframework.test.web.servlet.ResultActions actions) throws Exception {
        return objectMapper.readTree(actions.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    /** Recorre las páginas hasta encontrar el negocio (la base de pruebas se comparte con otras clases). */
    private JsonNode findItem(long businessId) throws Exception {
        int page = 0;
        while (true) {
            JsonNode data = json(getAs(URL + "?size=100&page=" + page, superAdminToken)).path("data");
            for (JsonNode item : data.path("content")) {
                if (item.path("id").asLong() == businessId) {
                    return item;
                }
            }
            page++;
            if (page >= data.path("totalPages").asInt()) {
                throw new AssertionError("Negocio no listado: " + businessId);
            }
        }
    }

    private long createBusiness(String label, String ownerEmail) throws Exception {
        String body = """
                {"business":{"name":"Negocio %s %s","phone":"+595981000000","timezone":"America/Asuncion"},
                 "owner":{"firstName":"Ana","lastName":"Gómez","email":"%s","password":"%s"}}
                """.formatted(label, suffix, ownerEmail, PASSWORD);
        String response = mockMvc.perform(post(URL)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + superAdminToken)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).path("data").path("id").asLong();
    }

    private void saveUser(String email, String firstName, String lastName, UserRole role, Business business) {
        User user = new User();
        user.setFirstName(firstName);
        user.setLastName(lastName);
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

    private String createAndLogin(String ownerToken, String role) throws Exception {
        String email = role.toLowerCase() + "-" + UUID.randomUUID() + "@example.com";
        mockMvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ownerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"firstName\":\"Luis\",\"lastName\":\"Gómez\",\"email\":\"" + email
                                + "\",\"password\":\"" + PASSWORD + "\",\"role\":\"" + role + "\"}"))
                .andExpect(status().isCreated());
        return login(email);
    }

}
