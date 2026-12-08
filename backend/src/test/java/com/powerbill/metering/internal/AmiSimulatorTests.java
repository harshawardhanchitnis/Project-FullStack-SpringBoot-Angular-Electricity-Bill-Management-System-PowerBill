package com.powerbill.metering.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

import com.powerbill.consumer.MeterDirectory;
import com.powerbill.consumer.MeterDirectory.Meter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

/** The demo telemetry simulator only writes readings for demo meters. */
@ExtendWith(MockitoExtension.class)
class AmiSimulatorTests {
    @Mock JdbcClient db;
    @Mock MeterDirectory meters;

    @Test
    void simulateRefusesAMeterThatIsNotADemoMeter() {
        var simulator = new AmiSimulator(db, meters);
        UUID id = UUID.randomUUID();
        when(meters.meter(id)).thenReturn(meter(id, "M-PROD-0001"));

        assertThatThrownBy(() -> simulator.simulate(id, 3)).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> {
                    assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(error.getReason()).isEqualTo("Select a demo meter.");
                });
        verifyNoInteractions(db);
    }

    @Test
    void extendRefusesAMeterThatIsNotADemoMeter() {
        var simulator = new AmiSimulator(db, meters);
        UUID id = UUID.randomUUID();
        when(meters.meter(id)).thenReturn(meter(id, "DEMO-M-0001"));

        assertThatThrownBy(() -> simulator.extend(id, 13)).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verifyNoInteractions(db);
    }

    private static Meter meter(UUID id, String serial) {
        return new Meter(id, UUID.randomUUID(), serial, "DOMESTIC", new BigDecimal("5"), false, null, null, "ACTIVE",
                OffsetDateTime.parse("2024-01-01T00:00:00Z"), 1);
    }
}
