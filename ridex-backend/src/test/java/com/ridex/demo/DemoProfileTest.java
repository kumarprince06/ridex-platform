package com.ridex.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.ridex.auth.service.AuthService;
import com.ridex.auth.repository.UserRepository;
import com.ridex.auth.enums.AppContext;
import com.ridex.auth.enums.UserRole;
import com.ridex.auth.dto.LoginRequest;
import com.ridex.dispatch.service.DriverDutyService;
import com.ridex.dispatch.dto.DutyRequest;

// Its own Postgres and Redis, not the shared @IntegrationTest pair: the seeded accounts would
// collide with other test classes' fixtures.
@SpringBootTest
@ActiveProfiles("demo")
@Import(DemoProfileTest.Containers.class)
class DemoProfileTest {

    private static final String PASSWORD = "Ridex@123";

    @Autowired private DemoSeeder seeder;
    @Autowired private Flyway flyway;
    @Autowired private AuthService authService;
    @Autowired private UserRepository userRepository;
    @Autowired private DriverDutyService driverDutyService;
    @Autowired private WebApplicationContext context;

    @Test
    void eachSeededAccountSignsIntoItsOwnApp() {
        assertThat(login(DemoSeeder.RIDER_EMAIL, AppContext.RIDER).roles()).containsExactly(UserRole.RIDER);
        assertThat(login(DemoSeeder.DRIVER_EMAIL, AppContext.DRIVER).roles()).containsExactly(UserRole.DRIVER);
        assertThat(login(DemoSeeder.ADMIN_EMAIL, AppContext.ADMIN).roles()).containsExactly(UserRole.SUPER_ADMIN);
    }

    @Test
    void theSeededDriverPassesEligibilityAndCanGoOnDuty() {
        String driverId = userRepository.findByEmail(DemoSeeder.DRIVER_EMAIL).orElseThrow().getId();

        // Step one of the walkthrough: approval, documents and vehicle all have to hold.
        assertThatCode(() -> driverDutyService.setDuty(driverId, new DutyRequest(true, 26.9124, 75.7873)))
                .doesNotThrowAnyException();
    }

    @Test
    void seedingAgainCreatesNothing() {
        long before = userRepository.count();

        // A restart runs the seeder again.
        seeder.seed();

        assertThat(userRepository.count()).isEqualTo(before);
    }

    @Test
    void theDemoCanNeverDropTheSchema() {
        assertThatThrownBy(flyway::clean).isInstanceOf(FlywayException.class);
    }

    @Test
    void bookingIsRateLimitedOnTheDemo() throws Exception {
        var mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(SecurityMockMvcConfigurers.springSecurity()).build();

        // Outside the demo only auth and estimates are limited; here anyone can sign in, so a
        // booking flood is as open as a login one. The filter runs before authentication.
        int last = 0;
        for (int i = 0; i <= 30; i++) {
            last = mockMvc.perform(post("/api/v1/rides").header("X-Forwarded-For", "203.0.113.7"))
                    .andReturn().getResponse().getStatus();
        }
        assertThat(last).isEqualTo(429);
    }

    private com.ridex.auth.dto.LoginResponse login(String email, AppContext app) {
        return authService.login(new LoginRequest(email, PASSWORD, app), "demo-test", "127.0.0.1");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Containers {

        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("ridex_demo_test");
        }

        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> redis() {
            return new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
        }
    }
}
