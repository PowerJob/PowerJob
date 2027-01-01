package tech.powerjob.worker.persistence.db;

import tech.powerjob.common.utils.CommonUtils;
import tech.powerjob.common.utils.JavaUtils;
import tech.powerjob.worker.common.constants.StoreStrategy;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.h2.Driver;
import tech.powerjob.worker.common.utils.PowerFileUtils;

import javax.sql.DataSource;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;

/**
 * 数据库连接管理
 *
 * @author tjq
 * @since 2020/3/17
 */
@Slf4j
public class ConnectionFactory {

    private volatile DataSource dataSource;

    private static final String DB_NAME = "powerjob_worker_db";
    /**
     * 数据库文件超过该时间没有修改才会清理，避免误删其他 worker 正在创建的数据库
     */
    private static final long LEFTOVER_MIN_AGE_MS = TimeUnit.HOURS.toMillis(1);

    /**
     * 当前进程正在使用的数据库目录。使用系统属性而不是静态变量，因为同一进程里的 worker 可能由不同的类加载器加载（比如 Tomcat 部署多个应用）
     */
    private static final String IN_USE_KEY_PREFIX = "powerjob.worker.h2.in-use.";

    private final String H2_BASE_PATH = PowerFileUtils.workspace() + "/h2/";
    private final String H2_DIRECTORY_NAME = CommonUtils.genUUID();
    private final String H2_PATH = H2_BASE_PATH + H2_DIRECTORY_NAME + "/";
    /**
     * 关闭 H2 的查询结果缓存：查询正好碰上另一个连接提交时，H2 可能把旧结果当作最新结果缓存，同一个连接重复该查询会一直拿到旧结果，直到有新的写入或新的连接，实例可能因此长时间显示运行中。
     * H2 2.3.232 已修复，但要求 Java 11，支持 Java 8 期间不能去掉。<a href="https://github.com/h2database/h2database/issues/3894">h2database#3894</a>
     */
    private static final String DISABLE_RESULT_CACHE = ";OPTIMIZE_REUSE_RESULTS=FALSE";
    private final String DISK_JDBC_URL = String.format("jdbc:h2:file:%s" + DB_NAME + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=false" + DISABLE_RESULT_CACHE, H2_PATH);
    private final String MEMORY_JDBC_URL = String.format("jdbc:h2:mem:%spowerjob_worker_db;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=false" + DISABLE_RESULT_CACHE, H2_PATH);

    public Connection getConnection() throws SQLException {
        return dataSource.getConnection();
    }

    public synchronized void initDatasource(StoreStrategy strategy) {

        // H2 兼容性问题较多，前置输出版本方便排查
        log.info("[PowerDatasource] H2 database version: {}", JavaUtils.determinePackageVersion(Driver.class));

        // 兼容单元测试，否则没办法单独测试 DAO 层了
        strategy = strategy == null ? StoreStrategy.DISK : strategy;

        if (strategy == StoreStrategy.DISK) {
            System.setProperty(IN_USE_KEY_PREFIX + H2_DIRECTORY_NAME, "true");
            deleteLeftovers();
        }

        HikariConfig config = new HikariConfig();
        config.setDriverClassName(Driver.class.getName());
        config.setJdbcUrl(strategy == StoreStrategy.DISK ? DISK_JDBC_URL : MEMORY_JDBC_URL);
        config.setAutoCommit(true);
        // 池中最小空闲连接数量
        config.setMinimumIdle(2);
        // 池中最大连接数量
        config.setMaximumPoolSize(32);
        dataSource = new HikariDataSource(config);

        log.info("[PowerDatasource] init h2 datasource successfully, use url: {}", config.getJdbcUrl());

        // JVM 关闭时删除数据库文件
        try {
            FileUtils.forceDeleteOnExit(new File(H2_PATH));
            log.info("[PowerDatasource] delete worker db file[{}] on JVM exit successfully", H2_PATH);
        }catch (Throwable t) {
            log.warn("[PowerDatasource] delete file on JVM exit failed: {}", H2_PATH, t);
        }
    }

    /**
     * worker 被强制结束（比如 kill -9）时来不及删除数据库文件，由之后启动的 worker 清理
     */
    private void deleteLeftovers() {
        try {
            File[] directories = new File(H2_BASE_PATH).listFiles(File::isDirectory);
            if (directories == null) {
                return;
            }
            for (File directory : directories) {
                // 不能打开当前进程正在使用的文件：在 POSIX 系统上，关闭时会释放整个进程对该文件持有的锁
                if (System.getProperty(IN_USE_KEY_PREFIX + directory.getName()) != null) {
                    continue;
                }
                File dbFile = new File(directory, DB_NAME + ".mv.db");
                if (dbFile.isFile() && System.currentTimeMillis() - dbFile.lastModified() > LEFTOVER_MIN_AGE_MS && !isInUse(dbFile)) {
                    boolean deleted = FileUtils.deleteQuietly(directory);
                    log.info("[PowerDatasource] delete worker db file[{}] left by a killed worker, success: {}", directory, deleted);
                }
            }
        } catch (Throwable t) {
            log.warn("[PowerDatasource] delete the db files left by killed workers failed", t);
        }
    }

    /**
     * H2 使用期间一直持有数据库文件的锁，进程无论如何退出，操作系统都会释放
     */
    private static boolean isInUse(File dbFile) {
        try (RandomAccessFile file = new RandomAccessFile(dbFile, "rw"); FileLock lock = file.getChannel().tryLock()) {
            return lock == null;
        } catch (Exception e) {
            // 无法判断，不删除
            return true;
        }
    }

}
