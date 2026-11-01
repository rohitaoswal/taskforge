package com.taskforge.api.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HealthServiceTest {

    private DataSource dataSource;
    private Connection connection;
    private HealthService healthService;

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        healthService = new HealthService(dataSource);
    }

    @Test
    void reportsUpWhenTheDatabaseConnectionIsValid() throws SQLException {
        when(connection.isValid(2)).thenReturn(true);

        HealthResponse response = healthService.check();

        assertEquals("UP", response.status());
        assertEquals("UP", response.database());
        assertNotNull(response.timestamp());
        verify(connection).isValid(2);
        verify(connection).close();
    }

    @Test
    void reportsDownWhenTheDatabaseConnectionIsInvalid() throws SQLException {
        when(connection.isValid(2)).thenReturn(false);

        HealthResponse response = healthService.check();

        assertEquals("DOWN", response.status());
        assertEquals("DOWN", response.database());
        assertNotNull(response.timestamp());
        verify(connection).close();
    }

    @Test
    void reportsDownWhenNoConnectionCanBeObtained() throws SQLException {
        when(dataSource.getConnection()).thenThrow(new SQLException("connection refused"));

        HealthResponse response = healthService.check();

        assertEquals("DOWN", response.status());
        assertEquals("DOWN", response.database());
        assertNotNull(response.timestamp());
    }
}
