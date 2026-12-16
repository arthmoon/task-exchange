package ru.exchange.emulator;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Эмулятор внешнего сервиса: отдельное приложение с собственной базой данных (D08). */
@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
public class EmulatorApplication {
    public static void main(String[] args) {
        SpringApplication.run(EmulatorApplication.class, args);
    }
}
