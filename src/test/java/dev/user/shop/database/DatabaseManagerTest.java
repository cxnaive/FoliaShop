package dev.user.shop.database;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseManagerTest {

    @Test
    void detectsMySqlSkipLockedByMajorVersion() {
        assertTrue(DatabaseManager.parseSupportsSkipLocked("MySQL", "8.4.11", 8, 4));
        assertTrue(DatabaseManager.parseSupportsSkipLocked("MySQL", "8.0.36", 8, 0));
        assertFalse(DatabaseManager.parseSupportsSkipLocked("MySQL", "5.7.44", 5, 7));
    }

    @Test
    void detectsMariaDbSkipLockedWithMySqlReplicationPrefix() {
        assertTrue(DatabaseManager.parseSupportsSkipLocked(
                "MySQL", "5.5.5-10.11.19-MariaDB-ubu2204", 5, 5));
        assertTrue(DatabaseManager.parseSupportsSkipLocked(
                "MySQL", "5.5.5-10.6.0-MariaDB", 5, 5));
        assertTrue(DatabaseManager.parseSupportsSkipLocked(
                "MySQL", "5.5.5-11.4.2-MariaDB", 5, 5));
        assertFalse(DatabaseManager.parseSupportsSkipLocked(
                "MySQL", "5.5.5-10.5.24-MariaDB", 5, 5));
    }

    @Test
    void detectsMariaDbSkipLockedWithoutPrefix() {
        assertTrue(DatabaseManager.parseSupportsSkipLocked(
                "MariaDB", "10.11.19-MariaDB-ubu2204", 10, 11));
        assertTrue(DatabaseManager.parseSupportsSkipLocked(
                "MariaDB", "11.4.2-MariaDB", 11, 4));
        assertFalse(DatabaseManager.parseSupportsSkipLocked(
                "MariaDB", "10.5.24-MariaDB", 10, 5));
    }
}
