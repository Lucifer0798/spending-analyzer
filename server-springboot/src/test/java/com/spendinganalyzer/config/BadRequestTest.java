package com.spendinganalyzer.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A request that makes no sense is the caller's mistake: a 400 that says so, not a 500 in the server log. */
@SpringBootTest(properties = "app.auth.password=")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class BadRequestTest {

    @Autowired
    private MockMvc mockMvc;

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {"{\"name\":", "", "[1, 2]", "null-ish"})
    @DisplayName("a body that's missing, cut off or the wrong kind of JSON")
    void unreadableBody(String body) throws Exception {
        mockMvc.perform(post("/api/accounts").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(containsString("request body")));
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"GET, /api/transactions?accountId=abc, accountId", "PATCH, /api/transactions/abc, id"})
    @DisplayName("letters where there should be a number")
    void lettersForANumber(String method, String url, String name) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), url).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("'" + name + "' isn't valid: abc"));
    }
}
