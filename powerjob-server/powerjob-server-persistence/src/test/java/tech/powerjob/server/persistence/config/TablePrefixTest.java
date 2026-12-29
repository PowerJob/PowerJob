package tech.powerjob.server.persistence.config;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.boot.orm.jpa.EntityManagerFactoryBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The prefix can be set like every other property, for example by a command line argument. GitHub#981
 *
 * @author Echo009
 * @since 2026/12/29
 */
class TablePrefixTest {

    @ParameterizedTest
    @CsvSource({"pj_, pj_job_info", "'', job_info", ", job_info"})
    void prefixIsReadFromTheEnvironment(String prefix, String table) {
        MockEnvironment environment = new MockEnvironment();
        if (prefix != null) {
            environment.setProperty("oms.table-prefix", prefix);
        }
        HikariDataSource dataSource = DataSourceBuilder.create().type(HikariDataSource.class).driverClassName("org.h2.Driver").url("jdbc:h2:mem:prefix-" + prefix + ";MODE=LEGACY;DB_CLOSE_DELAY=-1").username("sa").password("").build();
        EntityManagerFactoryBuilder builder = new EntityManagerFactoryBuilder(new HibernateJpaVendorAdapter(), Collections.emptyMap(), null);

        LocalContainerEntityManagerFactoryBean factory = new RemoteJpaConfig().initRemoteEntityManagerFactory(dataSource, new MultiDatasourceProperties(), builder, environment);
        factory.afterPropertiesSet();
        try {
            List<String> tables = new JdbcTemplate(dataSource).queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema = 'PUBLIC'", String.class)
                    .stream().map(name -> name.toLowerCase(Locale.ROOT)).collect(Collectors.toList());
            assertTrue(tables.contains(table), tables.toString());
            assertTrue(tables.stream().allMatch(name -> prefix == null || name.startsWith(prefix)), tables.toString());
        } finally {
            factory.destroy();
            dataSource.close();
        }
    }
}
