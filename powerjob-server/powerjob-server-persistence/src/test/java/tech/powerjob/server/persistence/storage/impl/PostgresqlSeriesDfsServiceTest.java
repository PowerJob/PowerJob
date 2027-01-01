package tech.powerjob.server.persistence.storage.impl;

import tech.powerjob.server.persistence.storage.AbstractDFsService;

/**
 * PostgresqlSeriesDfsServiceTest
 *
 * @author Echo009
 * @since 2026-12-31
 */
class PostgresqlSeriesDfsServiceTest extends AbstractSqlSeriesDfsServiceTest {

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:mem:postgresql_series_dfs;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }

    @Override
    protected AbstractDFsService createService() throws Exception {
        PostgresqlSeriesDfsService.PostgresqlProperty property = new PostgresqlSeriesDfsService.PostgresqlProperty()
                .setDriver(H2_DRIVER)
                .setUrl(jdbcUrl())
                .setUsername(H2_USERNAME)
                .setPassword("")
                .setAutoCreateTable(true);
        PostgresqlSeriesDfsService service = new PostgresqlSeriesDfsService();
        service.initDatabase(property);
        service.initTable(property);
        return service;
    }
}
