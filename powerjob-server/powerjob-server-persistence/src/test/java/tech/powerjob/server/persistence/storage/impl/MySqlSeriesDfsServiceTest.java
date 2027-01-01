package tech.powerjob.server.persistence.storage.impl;

import tech.powerjob.server.persistence.storage.AbstractDFsService;

/**
 * MySqlSeriesDfsServiceTest
 *
 * @author tjq
 * @since 2023/8/10
 */
class MySqlSeriesDfsServiceTest extends AbstractSqlSeriesDfsServiceTest {

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:mem:mysql_series_dfs;MODE=MySQL;DB_CLOSE_DELAY=-1";
    }

    @Override
    protected AbstractDFsService createService() throws Exception {
        MySqlSeriesDfsService.MySQLProperty property = new MySqlSeriesDfsService.MySQLProperty()
                .setDriver(H2_DRIVER)
                .setUrl(jdbcUrl())
                .setUsername(H2_USERNAME)
                .setPassword("")
                .setAutoCreateTable(true);
        MySqlSeriesDfsService service = new MySqlSeriesDfsService();
        service.initDatabase(property);
        service.initTable(property);
        return service;
    }
}
