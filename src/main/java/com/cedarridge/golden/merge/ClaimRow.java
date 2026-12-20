package com.cedarridge.golden.merge;

import java.time.LocalDate;

public record ClaimRow(String memberId, String code, LocalDate serviceDate, LocalDate receivedDate, String note) {
}
