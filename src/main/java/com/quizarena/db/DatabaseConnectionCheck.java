package com.quizarena.db;

import java.sql.SQLException;

/** Verifies the launcher settings before the Windows database profile is saved. */
public final class DatabaseConnectionCheck {
    private DatabaseConnectionCheck() {
    }

    public static void main(String[] args) {
        var source = DataSourceFactory.create(DatabaseConfig.fromEnv(System.getenv()));
        try (var connection = source.getConnection()) {
            if (!connection.isValid(5)) {
                throw new IllegalStateException("MySQL did not validate the connection.");
            }
        } catch (SQLException failure) {
            String detail = failure.getSQLState() == null ? failure.getMessage()
                    : "SQLState " + failure.getSQLState() + ": " + failure.getMessage();
            throw new IllegalStateException("Check the MySQL service, database name and account details (" + detail + ").");
        }
    }
}
