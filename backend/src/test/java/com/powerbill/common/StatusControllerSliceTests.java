package com.powerbill.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;

/** The public status endpoint, its demo-mode flag and the correlation ID it echoes. */
@WebMvcTest(StatusController.class)
@Import(WebSliceSupport.class)
class StatusControllerSliceTests {

    @Autowired MockMvc mvc;

    @Test
    void anyoneCanReadTheServiceStatus() throws Exception {
        mvc.perform(get("/api/v1/status").header("X-Request-Id", "status-slice"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "status-slice"))
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.service").value("gridiq-core"))
                .andExpect(jsonPath("$.demoMode").value(false));
    }

    @Test
    void aForgedRequestIdIsReplacedRatherThanEchoed() throws Exception {
        mvc.perform(get("/api/v1/status").header("X-Request-Id", "bad id\r\nX-Injected: 1"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", not(containsString("bad"))));
    }

    @Test
    void demoModeNeedsTheDevProfileAndTheDemoFlagWithoutProd() {
        var environment = new MockEnvironment();
        assertThat(new StatusController(environment).status().demoMode()).isFalse();

        environment.setActiveProfiles("dev");
        assertThat(new StatusController(environment).status().demoMode()).isFalse();

        environment.setProperty("gridiq.demo.enabled", "true");
        assertThat(new StatusController(environment).status().demoMode()).isTrue();

        environment.setActiveProfiles("dev", "prod");
        assertThat(new StatusController(environment).status().demoMode()).isFalse();
    }
}
