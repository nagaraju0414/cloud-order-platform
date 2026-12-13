package com.cloudorder.paymentservice;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "dynamodb.region=ap-south-1",
        "dynamodb.endpoint=http://localhost:8000",
        "dynamodb.table-name=payments",
        "management.endpoint.health.probes.enabled=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("docker")
class PaymentServiceApplicationTests {

    @Autowired
    private Environment environment;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void contextLoads() {
        assertThat(environment.getProperty("server.port")).isEqualTo("8083");
    }

    @Test
    void readinessHealthEndpointIsExposed() throws Exception {
        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk());
    }

}
