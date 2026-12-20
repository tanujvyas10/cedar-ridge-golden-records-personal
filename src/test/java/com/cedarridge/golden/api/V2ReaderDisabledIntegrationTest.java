package com.cedarridge.golden.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.io.InputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Rollback switch: V2_READER_ENABLED=false must give exactly the pre-v2 service. */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:golden-${random.uuid};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
        "app.ingest.v2-enabled=false"})
@AutoConfigureMockMvc
class V2ReaderDisabledIntegrationTest {

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;

    @Test
    void v2UploadsAreRefusedAndSeedIsV1Only() throws Exception {
        String v2;
        try (InputStream in = new ClassPathResource("seed/members_v2_overlap.json").getInputStream()) {
            v2 = new String(in.readAllBytes());
        }
        mvc.perform(post("/v1/ingest/members").header("X-API-Key", "demo-cedar-ridge-key")
                .contentType(MediaType.APPLICATION_JSON).content(v2)).andExpect(status().isBadRequest());

        JsonNode status = mapper.readTree(mvc.perform(get("/admin/status").header("X-API-Key", "demo-cedar-ridge-key"))
                .andReturn().getResponse().getContentAsString());
        assertThat(status.at("/counts/golden_records").asInt()).isEqualTo(112);
        assertThat(status.at("/counts/source_member_rows").asInt()).isEqualTo(115);
        assertThat(status.get("source_member_rows_by_schema").toString()).doesNotContain("v2");
    }
}
