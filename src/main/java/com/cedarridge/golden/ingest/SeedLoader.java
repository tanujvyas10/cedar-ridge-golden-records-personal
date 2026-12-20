package com.cedarridge.golden.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Loads the bundled exports. Runs before the app reports ready, and is safe to run on every boot
 * because ingest is idempotent.
 */
@Component
public class SeedLoader implements ApplicationRunner {

    static final List<String> MEMBER_FILES = List.of("members_page_1.json", "members_page_2.json");
    static final String CLAIMS_FILE = "recent_claims.json";

    private final IngestService ingest;
    private final ObjectMapper mapper;
    private final boolean enabled;
    private final String tenant;

    public SeedLoader(IngestService ingest, ObjectMapper mapper,
                      @Value("${app.seed.enabled}") boolean enabled,
                      @Value("${app.seed.tenant}") String tenant) {
        this.ingest = ingest;
        this.mapper = mapper;
        this.enabled = enabled;
        this.tenant = tenant;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        if (enabled) {
            load(tenant);
        }
    }

    public List<IngestService.IngestResult> load(String targetTenant) throws IOException {
        List<IngestService.IngestResult> results = new ArrayList<>();
        for (String file : MEMBER_FILES) {
            try (InputStream in = new ClassPathResource("seed/" + file).getInputStream()) {
                results.add(ingest.ingestMembers(targetTenant, file, mapper.readTree(in)));
            }
        }
        try (InputStream in = new ClassPathResource("seed/" + CLAIMS_FILE).getInputStream()) {
            results.add(ingest.ingestClaims(targetTenant, CLAIMS_FILE, mapper.readTree(in)));
        }
        return results;
    }
}
