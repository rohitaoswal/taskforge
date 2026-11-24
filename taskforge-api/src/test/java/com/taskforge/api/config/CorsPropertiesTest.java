package com.taskforge.api.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class CorsPropertiesTest {

    @Test
    void defaultsToTheLocalViteOrigin() {
        assertEquals(List.of("http://localhost:5173"), new CorsProperties(null).allowedOrigins());
    }

    @Test
    void rejectsWildcardsAndNonOriginValues() {
        assertThrows(IllegalStateException.class, () -> new CorsProperties(List.of("*")));
        assertThrows(
                IllegalStateException.class,
                () -> new CorsProperties(List.of("http://localhost:5173/path")));
    }
}
