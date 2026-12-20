package com.cedarridge.golden.api;

import com.cedarridge.golden.ingest.IngestService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.Map;

/** Error bodies never echo request payloads, so member data cannot leak into responses or logs. */
@RestControllerAdvice
public class ApiErrors {

    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(IngestService.InvalidPayloadException.class)
    ResponseEntity<Map<String, String>> invalid(IngestService.InvalidPayloadException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class})
    ResponseEntity<Map<String, String>> malformed(Exception e) {
        return ResponseEntity.badRequest().body(Map.of("error", "malformed request"));
    }

    @ExceptionHandler(IngestService.UnknownMemberException.class)
    ResponseEntity<Map<String, String>> unknownMember() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "member not found"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, String>> unexpected(Exception e) {
        log.atError().setMessage("unhandled error").addKeyValue("exception", e.getClass().getName()).log();
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", "internal error"));
    }
}
