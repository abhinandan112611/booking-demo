package booking.web;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * ADDS web application entry point.
 * Component scanning covers booking.web and booking.railway only, so the engine package
 * (booking: Db, BookingService, scenarios) is NOT turned into Spring beans
 * and keeps running exactly as before with exec:java.
 */
@SpringBootApplication(scanBasePackages = {"booking.web", "booking.railway"})
@EnableConfigurationProperties(booking.railway.LoginProtectionSettings.class)
public class BookingApplication {
    public static void main(String[] args) {
        SpringApplication.run(BookingApplication.class, args);
    }
}
