package com.dcp.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dcp.notification.config.NotificationProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class NotificationPropertiesTest {

    @Test
    void defaultsMatchTheQueuePolicy() {
        NotificationProperties p = new NotificationProperties(null, "ops@dcp.test", null, null, null);
        assertThat(p.delivery()).isEqualTo("log");
        assertThat(p.maxAttempts()).as("delivery-limit 4 + 1 (ADR-0003 G1)").isEqualTo(5);
        assertThat(p.smtp().port()).isEqualTo(1025);
        assertThat(p.smtp().maxExchange()).as("8 x the 5 s SMTP timeout").isEqualTo(Duration.ofSeconds(40));
        assertThat(p.claimLease()).isEqualTo(Duration.ofMinutes(2));
    }

    @Test
    void theClaimLeaseMustOutlastAnySmtpExchange() {
        NotificationProperties.Smtp smtp = new NotificationProperties.Smtp(null, null, null, null, Duration.ofSeconds(5));
        assertThatThrownBy(() -> new NotificationProperties(null, "ops@dcp.test", null, Duration.ofSeconds(79), smtp))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("claim-lease");
        assertThat(new NotificationProperties(null, "ops@dcp.test", null, Duration.ofSeconds(80), smtp).claimLease())
                .isEqualTo(Duration.ofSeconds(80));
        assertThatThrownBy(() -> new NotificationProperties.Smtp(null, null, null, null, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void invalidSettingsStopTheService() {
        assertThatThrownBy(() -> new NotificationProperties("sms", "ops@dcp.test", null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationProperties("log", " ", null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationProperties("log", "ops@dcp.test", 0, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
