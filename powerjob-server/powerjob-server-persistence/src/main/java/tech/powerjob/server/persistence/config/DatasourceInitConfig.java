package tech.powerjob.server.persistence.config;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;

import com.zaxxer.hikari.HikariDataSource;

/**
 * 数据源初始化配置，自动创建数据库（如果不存在）。
 * <p>
 * 通过已实例化的 {@code omsRemoteDatasource}（HikariDataSource）读取 JDBC URL 及账密，
 * 无需先获取连接即可解析目标数据库名，之后通过 DriverManager 连接至数据库服务器（不携带
 * 数据库名）执行建库语句，从而保证 JPA/Hibernate 初始化时目标库一定存在。
 * <p>
 * 支持: MySQL、PostgreSQL、KingBase(人大金仓)、SQL Server、达梦(DM)、Oracle。
 * H2 会自动创建数据库文件，无需处理。
 * </p>
 *
 * @since 2020/4/27
 */
@Configuration(proxyBeanMethods = false)
public class DatasourceInitConfig {

    private static final Logger log = LoggerFactory.getLogger(DatasourceInitConfig.class);

    /**
     * 注入具名 DataSource（不通过 ObjectProvider，形成显式 Bean 依赖，
     * 确保 omsRemoteDatasource 在本 Bean 注入前已完成初始化）。
     * HikariDataSource 使用无参构造（DataSourceBuilder 默认行为），
     * 连接池此时尚未建立实际连接，可安全读取其 jdbcUrl/username/password 字段。
     */
    @Autowired(required = false)
    public void configurerDatabaseName(@Qualifier("omsRemoteDatasource") DataSource dataSource) {
        if (dataSource == null) {
            return;
        }

        // 解包至 HikariDataSource 以读取配置，不触发连接池初始化
        HikariDataSource hikariDs = unwrapHikari(dataSource);
        if (hikariDs == null) {
            log.warn("[DatasourceInit] DataSource is not HikariDataSource, skipping auto database creation");
            return;
        }

        String jdbcUrl = hikariDs.getJdbcUrl();
        String username = hikariDs.getUsername();
        String password = hikariDs.getPassword();
        String driverClassName = hikariDs.getDriverClassName();

        if (jdbcUrl == null || jdbcUrl.trim().isEmpty()) {
            log.debug("[DatasourceInit] No JDBC URL configured, skipping");
            return;
        }

        log.info("[DatasourceInit] Ensuring database existence for url: {}", maskUrl(jdbcUrl));
        try {
            if (driverClassName != null && !driverClassName.trim().isEmpty()) {
                Class.forName(driverClassName);
            }
            doAutoCreate(jdbcUrl, username, password);
        } catch (Exception e) {
            log.warn("[DatasourceInit] Auto create database failed, url={}, error={}",
                    maskUrl(jdbcUrl), e.getMessage());
        }
    }

    // ======================== 解包工具 ========================

    private static HikariDataSource unwrapHikari(DataSource ds) {
        if (ds instanceof HikariDataSource) {
            return (HikariDataSource) ds;
        }
        try {
            if (ds.isWrapperFor(HikariDataSource.class)) {
                return ds.unwrap(HikariDataSource.class);
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    // ======================== 分发逻辑 ========================

    private static void doAutoCreate(String jdbcUrl, String username, String password) {
        String lower = jdbcUrl.toLowerCase();
        if (lower.startsWith("jdbc:h2:")) {
            log.debug("[DatasourceInit] H2 auto-creates database file, skipping");
        } else if (lower.startsWith("jdbc:mysql:")) {
            handleMySql(jdbcUrl, username, password);
        } else if (lower.startsWith("jdbc:postgresql:")) {
            handlePostgreSqlLike(jdbcUrl, username, password, "postgres");
        } else if (lower.startsWith("jdbc:kingbase8:")) {
            handleKingBase8(jdbcUrl, username, password);
        } else if (lower.startsWith("jdbc:sqlserver:")) {
            handleSqlServer(jdbcUrl, username, password);
        } else if (lower.startsWith("jdbc:dm:")) {
            handleDaMeng(jdbcUrl, username, password);
        } else if (lower.startsWith("jdbc:oracle:")) {
            handleOracle(jdbcUrl, username, password);
        } else {
            log.info("[DatasourceInit] Unrecognized JDBC URL prefix, skipping auto-creation");
        }
    }

    // ======================== MySQL ========================
    // jdbc:mysql://host:port/dbname?params

    private static void handleMySql(String jdbcUrl, String username, String password) {
        String[] split = splitUrlAndParams(jdbcUrl);
        String urlPart = split[0];   // jdbc:mysql://host:port/dbname
        String params  = split[1];   // useUnicode=true&...

        int lastSlash = urlPart.lastIndexOf('/');
        if (lastSlash < 0 || lastSlash == urlPart.length() - 1) {
            return;
        }
        String dbName    = urlPart.substring(lastSlash + 1);
        // 连接到根路径 "/"，不指定数据库名
        String serverUrl = urlPart.substring(0, lastSlash + 1)
                + (params.isEmpty() ? "" : "?" + params);

        String sql = String.format(
                "CREATE DATABASE IF NOT EXISTS `%s` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci",
                dbName);
        withConnection(serverUrl, username, password, dbName, conn -> {
            try (Statement s = conn.createStatement()) {
                s.executeUpdate(sql);
                log.info("[DatasourceInit] MySQL database '{}' ensured to exist", dbName);
            }
        });
    }

    // ======================== PostgreSQL / KingBase ========================
    // jdbc:postgresql://host:port/dbname?params
    // jdbc:kingbase8://host:port/dbname?params

    private static void handlePostgreSqlLike(String jdbcUrl, String username, String password,
                                              String defaultDb) {
        String[] split = splitUrlAndParams(jdbcUrl);
        String urlPart = split[0];
        String params  = split[1];

        int lastSlash = urlPart.lastIndexOf('/');
        if (lastSlash < 0 || lastSlash == urlPart.length() - 1) {
            return;
        }
        String dbName    = urlPart.substring(lastSlash + 1);
        // 连接到默认库（postgres / TEST），再检查目标库是否存在
        String serverUrl = urlPart.substring(0, lastSlash + 1) + defaultDb
                + (params.isEmpty() ? "" : "?" + params);

        withConnection(serverUrl, username, password, dbName, conn -> {
            try (Statement s = conn.createStatement();
                 ResultSet rs = s.executeQuery(
                         "SELECT 1 FROM pg_database WHERE datname = '"
                                 + dbName.toLowerCase() + "'")) {
                if (!rs.next()) {
                    try (Statement cs = conn.createStatement()) {
                        cs.executeUpdate(String.format("CREATE DATABASE \"%s\"", dbName));
                        log.info("[DatasourceInit] Database '{}' created successfully", dbName);
                    }
                } else {
                    log.debug("[DatasourceInit] Database '{}' already exists", dbName);
                }
            }
        });
    }

    // ======================== KingBase8 (人大金仓) ========================
    // jdbc:kingbase8://host:port/dbname?params
    // KingBase8 does NOT guarantee a "powerjob" maintenance database; try well-known
    // system databases in order until one allows a connection.

    private static void handleKingBase8(String jdbcUrl, String username, String password) {
        String[] split = splitUrlAndParams(jdbcUrl);
        String urlPart = split[0];
        String params  = split[1];

        int lastSlash = urlPart.lastIndexOf('/');
        if (lastSlash < 0 || lastSlash == urlPart.length() - 1) {
            return;
        }
        String dbName    = urlPart.substring(lastSlash + 1);
        String baseUrl   = urlPart.substring(0, lastSlash + 1);
        String queryPart = params.isEmpty() ? "" : "?" + params;

        // Candidate maintenance databases available in KingBase8 by default.
        // Try in this order: TEST (common user DB), SYSTEM, template1, postgres.
        String[] candidates = {"TEST", "SYSTEM", "template1", "postgres"};

        for (String candidate : candidates) {
            if (candidate.equalsIgnoreCase(dbName)) {
                continue; // skip if the target DB is the same as the candidate
            }
            String serverUrl = baseUrl + candidate + queryPart;
            try (Connection conn = DriverManager.getConnection(serverUrl, username, password)) {
                try (Statement s = conn.createStatement();
                     ResultSet rs = s.executeQuery(
                             "SELECT 1 FROM pg_database WHERE datname = '"
                                     + dbName.toLowerCase() + "'")) {
                    if (!rs.next()) {
                        try (Statement cs = conn.createStatement()) {
                            cs.executeUpdate(String.format("CREATE DATABASE \"%s\"", dbName));
                            log.info("[DatasourceInit] KingBase8 database '{}' created successfully", dbName);
                        }
                    } else {
                        log.debug("[DatasourceInit] KingBase8 database '{}' already exists", dbName);
                    }
                }
                return; // handled successfully
            } catch (Exception e) {
                log.debug("[DatasourceInit] KingBase8 maintenance connect via '{}' failed, trying next: {}",
                        candidate, e.getMessage());
            }
        }
        log.warn("[DatasourceInit] KingBase8: could not connect to any maintenance database to ensure '{}' exists",
                dbName);
    }

    // ======================== SQL Server ========================
    // jdbc:sqlserver://host:port;databaseName=dbname;params

    private static void handleSqlServer(String jdbcUrl, String username, String password) {
        String dbName = extractProperty(jdbcUrl, "databaseName");
        if (dbName == null || dbName.isEmpty()) {
            return;
        }
        // 将目标库换成 master
        String serverUrl = jdbcUrl.replaceFirst("(?i)databaseName=[^;]*", "databaseName=master");
        String sql = String.format(
                "IF NOT EXISTS (SELECT name FROM sys.databases WHERE name = N'%s') CREATE DATABASE [%s]",
                dbName, dbName);
        withConnection(serverUrl, username, password, dbName, conn -> {
            try (Statement s = conn.createStatement()) {
                s.executeUpdate(sql);
                log.info("[DatasourceInit] SQL Server database '{}' ensured to exist", dbName);
            }
        });
    }

    // ======================== 达梦 DaMeng ========================
    // jdbc:dm://host:port/SCHEMA?params

    private static void handleDaMeng(String jdbcUrl, String username, String password) {
        String[] split = splitUrlAndParams(jdbcUrl);
        String urlPart = split[0];
        String params  = split[1];

        String afterProtocol = urlPart.substring(urlPart.indexOf("//") + 2);
        int slashPos = afterProtocol.indexOf('/');
        if (slashPos < 0) {
            return;
        }
        String schemaName = afterProtocol.substring(slashPos + 1);
        if (schemaName.isEmpty()) {
            return;
        }
        // 不带 Schema 连接至服务器
        String serverUrl = urlPart.substring(0, urlPart.lastIndexOf('/'))
                + (params.isEmpty() ? "" : "?" + params);

        withConnection(serverUrl, username, password, schemaName, conn -> {
            String upper = schemaName.toUpperCase();
            try (Statement s = conn.createStatement();
                 ResultSet rs = s.executeQuery(
                         "SELECT 1 FROM SYS.SYSOBJECTS WHERE NAME = '" + upper + "' AND TYPE$ = 'SCH'")) {
                if (!rs.next()) {
                    try (Statement cs = conn.createStatement()) {
                        cs.executeUpdate(String.format(
                                "CREATE SCHEMA \"%s\" AUTHORIZATION \"%s\"",
                                upper, username.toUpperCase()));
                        log.info("[DatasourceInit] DaMeng schema '{}' created successfully", schemaName);
                    }
                } else {
                    log.debug("[DatasourceInit] DaMeng schema '{}' already exists", schemaName);
                }
            }
        });
    }

    // ======================== Oracle ========================
    // jdbc:oracle:thin:@//host:port/service?currentSchema=schemaName
    //
    // Oracle has NO "CREATE DATABASE" concept.  The Oracle service (e.g. "orcl")
    // IS the database instance and already exists.  The "database" from the
    // application perspective is an Oracle SCHEMA, which is always owned by a USER.
    // Creating the schema therefore means: CREATE USER + GRANT.
    //
    // The datasource username should be a DBA / admin account (e.g. "system") so
    // that the maintenance connection succeeds even when the target schema does not
    // yet exist.  If username == schemaName and the user does not exist yet, the
    // connection will fail and a warning is logged – manual DBA intervention is
    // then required.

    private static void handleOracle(String jdbcUrl, String username, String password) {
        String schemaName = extractProperty(jdbcUrl, "currentSchema");
        if (schemaName == null || schemaName.isEmpty()) {
            log.debug("[DatasourceInit] No currentSchema in Oracle URL, skipping auto-creation");
            return;
        }
        // (?i) makes the match case-insensitive so ?CURRENTSCHEMA= / ?currentschema=
        // are all stripped correctly, consistent with extractProperty's behaviour.
        String baseUrl = jdbcUrl
                .replaceAll("(?i)[?&]currentSchema=[^&]*", "")
                .replaceAll("\\?$", "");

        withConnection(baseUrl, username, password, schemaName, conn -> {
            String upper = schemaName.toUpperCase();
            try (Statement s = conn.createStatement();
                 ResultSet rs = s.executeQuery(
                         "SELECT 1 FROM ALL_USERS WHERE USERNAME = '" + upper + "'")) {
                if (!rs.next()) {
                    try (Statement cs = conn.createStatement()) {
                        cs.executeUpdate(String.format(
                                "CREATE USER \"%s\" IDENTIFIED BY \"%s\"", upper, password));
                        cs.executeUpdate(String.format(
                                "GRANT CONNECT, RESOURCE TO \"%s\"", upper));
                        // Grant tablespace quota on the instance's default permanent
                        // tablespace (avoids hardcoding "USERS" which may not exist).
                        String defaultTs = queryDefaultTablespace(conn);
                        cs.executeUpdate(String.format(
                                "ALTER USER \"%s\" QUOTA UNLIMITED ON \"%s\"", upper, defaultTs));
                        log.info("[DatasourceInit] Oracle schema(user) '{}' created successfully (tablespace: {})",
                                schemaName, defaultTs);
                    }
                } else {
                    log.debug("[DatasourceInit] Oracle schema(user) '{}' already exists", schemaName);
                }
            }
        });
    }

    /** Returns the default permanent tablespace of the Oracle instance, falling back to "USERS". */
    private static String queryDefaultTablespace(Connection conn) {
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT PROPERTY_VALUE FROM DATABASE_PROPERTIES " +
                     "WHERE PROPERTY_NAME = 'DEFAULT_PERMANENT_TABLESPACE'")) {
            if (rs.next()) {
                String ts = rs.getString(1);
                if (ts != null && !ts.isEmpty()) {
                    return ts;
                }
            }
        } catch (Exception e) {
            log.debug("[DatasourceInit] Could not query Oracle default tablespace, using 'USERS': {}", e.getMessage());
        }
        return "USERS";
    }

    // ======================== 工具方法 ========================

    @FunctionalInterface
    private interface ConnectionCallback {
        void execute(Connection conn) throws Exception;
    }

    private static void withConnection(String url, String username, String password,
                                        String entityName, ConnectionCallback callback) {
        try (Connection conn = DriverManager.getConnection(url, username, password)) {
            callback.execute(conn);
        } catch (Exception e) {
            log.warn("[DatasourceInit] Failed processing '{}': {}", entityName, e.getMessage());
        }
    }

    /** 将 JDBC URL 按第一个 '?' 拆分为 [url, queryString] */
    private static String[] splitUrlAndParams(String url) {
        int idx = url.indexOf('?');
        return idx >= 0
                ? new String[]{url.substring(0, idx), url.substring(idx + 1)}
                : new String[]{url, ""};
    }

    /**
     * 从 JDBC URL 中提取指定 key 的值，分隔符支持 {@code ; ? &}。
     * 例: extractProperty("jdbc:sqlserver://h;databaseName=powerjob;encrypt=false", "databaseName") → "powerjob"
     */
    private static String extractProperty(String url, String key) {
        String lowerUrl  = url.toLowerCase();
        String lowerKey  = key.toLowerCase() + "=";
        int idx = lowerUrl.indexOf(lowerKey);
        if (idx < 0) {
            return null;
        }
        int start = idx + lowerKey.length();
        int end   = url.length();
        for (char d : new char[]{';', '?', '&'}) {
            int pos = url.indexOf(d, start);
            if (pos >= 0 && pos < end) {
                end = pos;
            }
        }
        return url.substring(start, end);
    }

    /** 对日志中的 URL 隐藏明文密码参数 */
    private static String maskUrl(String url) {
        return url.replaceAll("(?i)password=[^&;]*", "password=***");
    }
}