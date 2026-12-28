package tech.powerjob.server.persistence.config.dialect;

import org.hibernate.dialect.MySQL57Dialect;
import org.hibernate.type.descriptor.sql.LongVarcharTypeDescriptor;
import org.hibernate.type.descriptor.sql.SqlTypeDescriptor;

import java.sql.Types;

/**
 * 达梦数据库（DaMeng DM8）方言
 * <p>
 * 达梦 8 以 MySQL 兼容模式运行（URL 中 compatibleMode=mysql），因此继承 MySQL57Dialect。
 * 同时将 {@link Types#CLOB} 映射为 LONGVARCHAR，以避免 DM 驱动对 CLOB 的特殊处理。
 * <p>
 * 该方言在 JDBC URL 以 {@code jdbc:dm:} 开头时由 {@link tech.powerjob.server.persistence.config.RemoteJpaConfig}
 * 自动激活，也可通过以下配置手动指定：
 * <pre>
 * spring.datasource.remote.hibernate.properties.hibernate.dialect=\
 *   tech.powerjob.server.persistence.config.dialect.DaMengDialect
 * </pre>
 *
 * @since 2024
 */
public class DMDialect extends MySQL57Dialect {

    public DMDialect() {
        super();
        // 将 CLOB / LONGVARCHAR 统一为 TEXT，DM 的 MySQL 兼容模式支持该类型
        registerColumnType(Types.CLOB, "text");
        registerColumnType(Types.LONGVARCHAR, "text");
    }

    /**
     * MySQL57Dialect 默认返回 " engine=InnoDB ROW_FORMAT=DYNAMIC"，
     * 达梦没有 MySQL 的存储引擎概念，该语法会导致所有 CREATE TABLE 执行失败（DDL 静默跳过），
     * 最终表永远不会被创建。返回空字符串以禁用该后缀。
     */
    @Override
    public String getTableTypeString() {
        return "";
    }

    @Override
    public SqlTypeDescriptor getSqlTypeDescriptorOverride(int sqlCode) {
        // 让 @Lob String 字段走 LONGVARCHAR 路径，避免 DM 驱动 CLOB 读写问题
        if (sqlCode == Types.CLOB) {
            return LongVarcharTypeDescriptor.INSTANCE;
        }
        return super.getSqlTypeDescriptorOverride(sqlCode);
    }
}
