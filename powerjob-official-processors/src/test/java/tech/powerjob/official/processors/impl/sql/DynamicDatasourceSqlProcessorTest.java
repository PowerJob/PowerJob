package tech.powerjob.official.processors.impl.sql;

import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.official.processors.TestUtils;
import tech.powerjob.official.processors.util.SecurityUtils;
import tech.powerjob.worker.core.processor.ProcessResult;
import tech.powerjob.worker.core.processor.TaskContext;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author tjq
 * @since 2021/3/14
 */
class DynamicDatasourceSqlProcessorTest {

    private final String jdbcUrl = "jdbc:h2:mem:" + UUID.randomUUID();
    /**
     * The database exists as long as this connection. Its user is the only one who is able to connect to it.
     */
    private Connection connection;

    @BeforeEach
    void setUp() throws Exception {
        connection = DriverManager.getConnection(jdbcUrl, "test_user", "test_password");
        connection.createStatement().execute("create table job_info (id bigint primary key)");
    }

    @AfterEach
    void tearDown() throws Exception {
        System.clearProperty(SecurityUtils.ENABLE_DYNAMIC_SQL_PROCESSOR);
        connection.close();
    }

    @Test
    void testSecurity() throws Exception {
        ProcessResult ps = new DynamicDatasourceSqlProcessor().process(genDynamicSqlCtx("test_password"));
        assertFalse(ps.isSuccess());
        assertTrue(ps.getMsg().contains(SecurityUtils.ENABLE_DYNAMIC_SQL_PROCESSOR), ps.getMsg());
        assertEquals(0, countJobs());
    }

    @Test
    void testProcess() throws Exception {
        System.setProperty(SecurityUtils.ENABLE_DYNAMIC_SQL_PROCESSOR, Boolean.TRUE.toString());
        ProcessResult ps = new DynamicDatasourceSqlProcessor().process(genDynamicSqlCtx("test_password"));
        assertTrue(ps.isSuccess(), ps.getMsg());
        assertEquals(1, countJobs());
    }

    @Test
    void testWrongPassword() throws Exception {
        System.setProperty(SecurityUtils.ENABLE_DYNAMIC_SQL_PROCESSOR, Boolean.TRUE.toString());
        assertFalse(new DynamicDatasourceSqlProcessor().process(genDynamicSqlCtx("wrong")).isSuccess());
        assertEquals(0, countJobs());
    }

    private int countJobs() throws SQLException {
        try (ResultSet rs = connection.createStatement().executeQuery("select count(*) from job_info")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private TaskContext genDynamicSqlCtx(String password) {
        JSONObject params = new JSONObject();

        // connection info
        params.put("jdbcUrl", jdbcUrl);
        params.put("user", "test_user");
        params.put("password", password);

        params.put("sql", "insert into job_info (id) values (1)");
        params.put("showResult", true);

        return TestUtils.genTaskContext(params.toJSONString());
    }
}
