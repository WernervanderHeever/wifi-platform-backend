package za.co.taxiwifi;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Modular monolith: one deployable, one package per business module
 * (auth, device, geo, ads, usage, billing, analytics, notification).
 * Modules talk to each other through plain Java calls, never through each other's tables'
 * internals where a service method exists, so any module can later be split out.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class TaxiWifiApplication {

    public static void main(String[] args) {
        SpringApplication.run(TaxiWifiApplication.class, args);
    }
}
