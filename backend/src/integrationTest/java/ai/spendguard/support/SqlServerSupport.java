package ai.spendguard.support;

import org.testcontainers.containers.MSSQLServerContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * One real SQL Server 2022 container per test JVM (singleton, 12 section 5.2). The local image is used as is; Testcontainers
 * only pulls when it is missing. Ryuk is disabled by the Gradle task (its image is not always pullable), so a shutdown hook
 * removes the container instead.
 */
public final class SqlServerSupport {

    public static final String IMAGE = "mcr.microsoft.com/mssql/server:2022-latest";
    public static final MSSQLServerContainer<?> CONTAINER = new MSSQLServerContainer<>(DockerImageName.parse(IMAGE))
            .acceptLicense();

    static {
        CONTAINER.start();
        Runtime.getRuntime().addShutdownHook(new Thread(CONTAINER::stop, "stop-sqlserver-container"));
    }

    private SqlServerSupport() {}

    public static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + CONTAINER.getHost() + ":" + CONTAINER.getMappedPort(MSSQLServerContainer.MS_SQL_SERVER_PORT)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    public static String saPassword() {
        return CONTAINER.getPassword();
    }
}
