package ru.exchange.emulator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SmokeTest {
    @Test
    void buildWorks() {
        assertThat(1 + 1).isEqualTo(2);
    }
}
