package com.cinemac;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication(scanBasePackages = {"com.cinemac", "io.github.openhongguo.web"})
@ConfigurationPropertiesScan(basePackages = {"com.cinemac", "io.github.openhongguo.web"})
public class CineMacApplication {
    public static void main(String[] args) {
        System.setProperty("java.net.preferIPv4Stack", "true");
        SpringApplication.run(CineMacApplication.class, args);
    }
}
