package dev.simplecore.simplix.auth.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nimbusds.jose.jwk.RSAKey;
import dev.simplecore.simplix.auth.security.SimpliXUserDetailsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * An application that sets {@code simplix.auth.security.require-https} starts, and its web chain
 * sends a request that did not arrive over HTTPS to the HTTPS address. The API chain is left as
 * it is.
 */
@DisplayName("simplix.auth.security.require-https")
class RequireHttpsWebChainTest {

    @Configuration
    @EnableAutoConfiguration
    static class App {
        // What an application on the SimpliX starter brings: Jackson 2's mapper and the users
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().registerModule(new JavaTimeModule());
        }

        @Bean
        SimpliXUserDetailsService userDetailsService(MessageSource messageSource) {
            return new SimpliXUserDetailsService() {
                @Override
                public MessageSource getMessageSource() {
                    return messageSource;
                }

                @Override
                public UserDetails loadUserByUsername(String username) {
                    throw new UsernameNotFoundException(username);
                }
            };
        }
    }

    private ConfigurableApplicationContext context;

    @AfterEach
    void stop() {
        if (context != null) {
            context.close();
        }
    }

    private MockMvc start(String... properties) {
        // No database: the data source auto-configuration is left out under the name each Spring Boot
        // generation gives it; a name that is not on the classpath is ignored
        String[] base = {"--server.port=0", "--spring.autoconfigure.exclude="
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration,"
                + "dev.simplecore.searchable.autoconfigure.SearchableJpaConfiguration"};
        String[] all = new String[base.length + properties.length + 1];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(properties, 0, all, base.length, properties.length);
        all[all.length - 1] = "--simplix.auth.jwe.encryption-key=" + tokenKey();
        // Command-line arguments: the module's own defaults stand above an application's default properties
        context = new SpringApplicationBuilder(App.class).web(WebApplicationType.SERVLET).run(all);
        return MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).apply(springSecurity()).build();
    }

    /** A token key made for the test: the token provider does not start without one. */
    private static String tokenKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            return new RSAKey.Builder((RSAPublicKey) pair.getPublic())
                    .privateKey((RSAPrivateKey) pair.getPrivate()).build().toJSONString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("the application starts with require-https set")
    void startsWithRequireHttps() {
        start("--simplix.auth.security.require-https=true");

        assertThat(context.isRunning()).isTrue();
    }

    @Test
    @DisplayName("a request of the web chain that did not arrive over HTTPS is sent to the HTTPS address")
    void plainRequestIsRedirected() throws Exception {
        MockMvc mvc = start("--simplix.auth.security.require-https=true");

        mvc.perform(get("http://console.example.com/error"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("https://console.example.com/error"));
    }

    @Test
    @DisplayName("a request of the web chain that arrived over HTTPS is not redirected to HTTPS")
    void secureRequestIsServed() throws Exception {
        MockMvc mvc = start("--simplix.auth.security.require-https=true");

        String location = mvc.perform(get("https://console.example.com/error").secure(true))
                .andReturn().getResponse().getHeader("Location");

        assertThat(location).isNull();
    }

    @Test
    @DisplayName("a plain request on a port with no known HTTPS port is not redirected and fails")
    void unknownPortFails() {
        MockMvc mvc = start("--simplix.auth.security.require-https=true");

        assertThatThrownBy(() -> mvc.perform(get("http://console.example.com:9090/error")))
                .hasMessageContaining("9090");
    }

    @Test
    @DisplayName("the API chain does not redirect to HTTPS")
    void apiChainIsLeftAsItIs() throws Exception {
        MockMvc mvc = start("--simplix.auth.security.require-https=true");

        mvc.perform(get("http://console.example.com/api/anything"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("without require-https a plain request of the web chain is not redirected to HTTPS")
    void defaultDoesNotRedirect() throws Exception {
        MockMvc mvc = start();

        String location = mvc.perform(get("http://console.example.com/error"))
                .andReturn().getResponse().getHeader("Location");

        assertThat(location).isNull();
    }
}
