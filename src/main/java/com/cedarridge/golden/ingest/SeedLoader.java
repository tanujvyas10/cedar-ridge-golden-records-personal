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
    /** Northstar v2 sample from the overlap drop. */
    static final List<String> V2_MEMBER_FILES = List.of("members_v2_overlap.json");

    private final IngestService ingest;
    private final ObjectMapper mapper;
    private final boolean enabled;
    private final String tenant;
    private final boolean includeV2;

    public SeedLoader(IngestService ingest, ObjectMapper mapper,
                      @Value("${app.seed.enabled}") boolean enabled,
                      @Value("${app.seed.tenant}") String tenant,
                      @Value("${app.seed.include-v2:true}") boolean includeV2,
                      @Value("${app.ingest.v2-enabled:true}") boolean v2Enabled) {
        this.includeV2 = includeV2 && v2Enabled;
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
        List<String> memberFiles = new ArrayList<>(MEMBER_FILES);
        if (includeV2) {
            memberFiles.addAll(V2_MEMBER_FILES);
        }
        for (String file : memberFiles) {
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
