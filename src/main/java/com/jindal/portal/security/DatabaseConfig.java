package com.jindal.portal.security;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.servlet.ServletException;
import javax.sql.DataSource;

/**
 * Hands out database connections from Tomcat's pooled JNDI DataSource {@value #JNDI_NAME}, and reads the
 * non-credential settings (e.g. {@code documents.basePath}) from {@code db.properties}.
 *
 * <p>The database address, user and password live only in Tomcat's
 * {@code conf/Catalina/localhost/jindal-portal.xml} (template: {@code deploy/jindal-portal.context.xml.example}),
 * never in this WAR or in source control. Closing a connection returns it to the pool.
 *
 * <p>When the JVM system property {@value #OVERRIDE_PROPERTY} names a readable file, settings are read from
 * that file instead of {@code db.properties} (e.g. a test Tomcat with its own upload folder).
 */
public final class DatabaseConfig {
    public static final String OVERRIDE_PROPERTY = "jindal.db.config";
    public static final String JNDI_NAME = "java:comp/env/jdbc/portal";

    private final DataSource dataSource;
    private final Properties properties;

    private DatabaseConfig(DataSource dataSource, Properties properties) {
        this.dataSource = dataSource;
        this.properties = properties;
    }

    public static DatabaseConfig load(ClassLoader loader) throws ServletException {
        Properties properties = new Properties();
        String override = System.getProperty(OVERRIDE_PROPERTY);
        try {
            if (override != null && !override.trim().isEmpty()) {
                Path file = Paths.get(override.trim());
                if (!Files.isReadable(file)) {
                    throw new ServletException("Settings override is not readable (" + OVERRIDE_PROPERTY + ").");
                }
                try (InputStream input = Files.newInputStream(file)) {
                    properties.load(input);
                }
            } else {
                try (InputStream input = loader.getResourceAsStream("db.properties")) {
                    if (input != null) properties.load(input);
                }
            }
        } catch (IOException exception) {
            throw new ServletException("Unable to read portal settings.", exception);
        }
        try {
            return new DatabaseConfig((DataSource) new InitialContext().lookup(JNDI_NAME), properties);
        } catch (NamingException | ClassCastException exception) {
            throw new ServletException("Database pool " + JNDI_NAME + " is not configured in Tomcat "
                    + "(conf/Catalina/localhost/jindal-portal.xml, see deploy/jindal-portal.context.xml.example).", exception);
        }
    }

    public Connection openConnection() throws SQLException {
        return dataSource.getConnection();
    }

    /** Optional non-credential setting, e.g. documents.basePath. Returns null when absent or blank. */
    public String property(String key) {
        String value = properties.getProperty(key);
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }
}
