package tech.powerjob.server.persistence.config;

import java.util.Map;
import java.util.Objects;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateProperties;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateSettings;
import org.springframework.boot.autoconfigure.orm.jpa.JpaProperties;
import org.springframework.boot.orm.jpa.EntityManagerFactoryBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.zaxxer.hikari.HikariDataSource;

import tech.powerjob.server.persistence.config.dialect.DMDialect;
import tech.powerjob.server.persistence.config.dialect.KingbaseDialect;

/**
 * 核心数据库 JPA 配置
 *
 * @author tjq
 * @since 2020/4/27
 */
@Configuration
@EnableTransactionManagement
@EnableJpaRepositories(
        // repository包名
        basePackages = RemoteJpaConfig.CORE_PACKAGES,
        // 实体管理bean名称
        entityManagerFactoryRef = "remoteEntityManagerFactory",
        // 事务管理bean名称
        transactionManagerRef = "remoteTransactionManager"
)
public class RemoteJpaConfig {

    public static final String CORE_PACKAGES = "tech.powerjob.server.persistence.remote";

    /**
     * 生成配置文件，包括 JPA配置文件和Hibernate配置文件，相当于以下三个配置
     * spring.jpa.show-sql=false
     * spring.jpa.open-in-view=false
     * spring.jpa.hibernate.ddl-auto=update
     *
     * @return 配置Map
     */
    private static Map<String, Object> genDatasourceProperties() {

        JpaProperties jpaProperties = new JpaProperties();
        jpaProperties.setOpenInView(false);
        jpaProperties.setShowSql(false);

        HibernateProperties hibernateProperties = new HibernateProperties();
        hibernateProperties.setDdlAuto("update");

        // 配置JPA自定义表名称策略
        hibernateProperties.getNaming().setPhysicalStrategy(PowerJobPhysicalNamingStrategy.class.getName());
        HibernateSettings hibernateSettings = new HibernateSettings();
        return hibernateProperties.determineHibernateProperties(jpaProperties.getProperties(), hibernateSettings);
    }

    @Primary
    @Bean(name = "remoteEntityManagerFactory")
    @DependsOn("datasourceInitConfig")
    public LocalContainerEntityManagerFactoryBean initRemoteEntityManagerFactory(
            @Qualifier("omsRemoteDatasource") DataSource omsRemoteDatasource,
            @Qualifier("multiDatasourceProperties") MultiDatasourceProperties properties,
            EntityManagerFactoryBuilder builder) {

        Map<String, Object> datasourceProperties = genDatasourceProperties();
        // 用户显式配置的 hibernate 属性（可覆盖自动检测值）
        datasourceProperties.putAll(properties.getRemote().getHibernate().getProperties());
        // 若用户未配置 hibernate.dialect，则根据 JDBC URL 自动推断
        autoDetectDialect(omsRemoteDatasource, datasourceProperties);

        return builder
                .dataSource(omsRemoteDatasource)
                .properties(datasourceProperties)
                .packages(CORE_PACKAGES)
                .persistenceUnit("remotePersistenceUnit")
                .build();
    }

    /**
     * 根据 HikariDataSource 的 JDBC URL 自动推断并设置 {@code hibernate.dialect}。
     * <p>
     * 仅当属性 Map 中尚未包含 {@code hibernate.dialect} 时生效，用户显式配置始终优先。
     * Hibernate 内置支持 MySQL / PostgreSQL / Oracle / SQL Server 的方言自动检测，
     * 此处额外处理它不认识的数据库（如达梦 DM、人大金仓 KingBase）。
     */
    private static void autoDetectDialect(DataSource dataSource, Map<String, Object> props) {
        if (props.containsKey("hibernate.dialect")) {
            return;
        }
        String url = extractJdbcUrl(dataSource);
        if (url == null) {
            return;
        }
        String lower = url.toLowerCase();
        String dialect = null;
        if (lower.startsWith("jdbc:dm:")) {
            dialect = DMDialect.class.getName();
        } else if (lower.startsWith("jdbc:kingbase8:")) {
        	dialect = KingbaseDialect.class.getName();
        }
        // MySQL / PostgreSQL / Oracle / SQL Server 由 Hibernate 自动检测，无需干预
        if (dialect != null) {
            props.put("hibernate.dialect", dialect);
        }
    }

    private static String extractJdbcUrl(DataSource ds) {
        if (ds instanceof HikariDataSource) {
            return ((HikariDataSource) ds).getJdbcUrl();
        }
        try {
            if (ds.isWrapperFor(HikariDataSource.class)) {
                return ds.unwrap(HikariDataSource.class).getJdbcUrl();
            }
        } catch (Exception ignore) {
        }
        return null;
    }


    @Primary
    @Bean(name = "remoteTransactionManager")
    public PlatformTransactionManager initRemoteTransactionManager(@Qualifier("remoteEntityManagerFactory") LocalContainerEntityManagerFactoryBean localContainerEntityManagerFactoryBean) {
        return new JpaTransactionManager(Objects.requireNonNull(localContainerEntityManagerFactoryBean.getObject()));
    }
}
