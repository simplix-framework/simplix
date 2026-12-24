package dev.simplecore.simplix.web.advice;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.simplecore.simplix.core.model.SimpliXApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.MessageSource;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("SimpliXExceptionHandler - a validation refusal repeats no value the client sent")
class SimpliXExceptionHandlerRejectedValueTest {

    private static final String TYPED = "short1";

    static class Account {

        @Size(min = 8)
        private String password;

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }
    }

    @RestController
    static class AccountController {

        @PostMapping("/accounts")
        String create(@Valid @RequestBody Account account) {
            return "ok";
        }

        @PostMapping("/accounts/batch")
        String createAll(@RequestBody List<@Valid Account> accounts) {
            return "ok";
        }

        @PostMapping("/accounts/token")
        String token(@RequestParam @Size(min = 8) String token) {
            return "ok";
        }
    }

    @RestControllerAdvice
    static class Advice extends SimpliXExceptionHandler<SimpliXApiResponse<Object>> {

        Advice(MessageSource messageSource) {
            super(messageSource, new ObjectMapper());
        }
    }

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new AccountController())
                .setControllerAdvice(new Advice(new StaticMessageSource()))
                .build();
    }

    @Test
    @DisplayName("Should answer a failed request body with the field and the constraint and without the value")
    void requestBody() throws Exception {
        mockMvc.perform(post("/accounts").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"" + TYPED + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VAL_VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errorDetail[0].field").value("password"))
                .andExpect(jsonPath("$.errorDetail[0].code").value("Size"))
                .andExpect(jsonPath("$.errorDetail[0].rejectedValue").doesNotExist())
                .andExpect(content().string(not(containsString(TYPED))));
    }

    @Test
    @DisplayName("Should answer a failed element of a collection body without the value")
    void collectionElement() throws Exception {
        mockMvc.perform(post("/accounts/batch").contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"password\":\"" + TYPED + "\"}]"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorDetail[0].field").value("[0].password"))
                .andExpect(jsonPath("$.errorDetail[0].rejectedValue").doesNotExist())
                .andExpect(content().string(not(containsString(TYPED))));
    }

    @Test
    @DisplayName("Should answer a failed handler method parameter without the argument")
    void methodParameter() throws Exception {
        mockMvc.perform(post("/accounts/token").param("token", TYPED))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VAL_VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errorDetail[0].code").value("Size"))
                .andExpect(jsonPath("$.errorDetail[0].rejectedValue").doesNotExist())
                .andExpect(content().string(not(containsString(TYPED))));
    }
}
