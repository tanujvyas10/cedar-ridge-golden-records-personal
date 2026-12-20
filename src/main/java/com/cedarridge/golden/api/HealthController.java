package com.cedarridge.golden.api;

import org.springframework.boot.actuate.health.HealthEndpoint;
import org.springframework.boot.actuate.health.HealthComponent;
import org.springframework.boot.actuate.health.Status;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Short aliases for the actuator liveness/readiness groups. Readiness includes the database. */
@RestController
public class HealthController {

    private final HealthEndpoint health;

    public HealthController(HealthEndpoint health) {
        this.health = health;
    }

    @GetMapping("/healthz")
    public ResponseEntity<HealthComponent> live() {
        return respond(health.healthForPath("liveness"));
    }

    @GetMapping("/readyz")
    public ResponseEntity<HealthComponent> ready() {
        return respond(health.healthForPath("readiness"));
    }

    private static ResponseEntity<HealthComponent> respond(HealthComponent component) {
        boolean up = component != null && Status.UP.equals(component.getStatus());
        return ResponseEntity.status(up ? 200 : 503).body(component);
    }
}
