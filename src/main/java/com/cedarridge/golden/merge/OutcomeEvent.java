package com.cedarridge.golden.merge;

import java.time.Instant;

public record OutcomeEvent(String memberId, Instant contactedAt, String outcome) {
    public static final String OPTED_OUT = "opted_out";
}
