package tech.powerjob.server.persistence.storage.impl;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.time.DateUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tech.powerjob.server.common.module.ServerInfo;
import tech.powerjob.server.extension.dfs.DFsService;
import tech.powerjob.server.extension.dfs.FileLocation;
import tech.powerjob.server.extension.dfs.StoreRequest;
import tech.powerjob.server.persistence.storage.AbstractDFsService;
import tech.powerjob.server.persistence.storage.Constants;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.util.Date;
import java.util.Locale;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 基于关系型数据库的存储，使用 H2 的兼容模式运行，不依赖外部服务
 *
 * @author Echo009
 * @since 2026-12-31
 */
abstract class AbstractSqlSeriesDfsServiceTest extends AbstractDfsServiceTest {

    protected static final String H2_DRIVER = "org.h2.Driver";
    protected static final String H2_USERNAME = "sa";

    @TempDir
    File tempDir;

    private DFsService dfsService;

    abstract protected String jdbcUrl();

    /**
     * 连接 {@link #jdbcUrl()} 并建表
     */
    abstract protected AbstractDFsService createService() throws Exception;

    @Override
    protected Optional<DFsService> fetchService() {
        if (dfsService == null) {
            dfsService = assertDoesNotThrow(() -> {
                AbstractDFsService service = createService();
                ServerInfo serverInfo = new ServerInfo();
                serverInfo.setIp("127.0.0.1");
                service.setServerInfo(serverInfo);
                return service;
            });
        }
        return Optional.of(dfsService);
    }

    @ParameterizedTest
    @CsvSource({
            Constants.LOG_BUCKET + "," + Constants.CONTAINER_BUCKET,
            Constants.CONTAINER_BUCKET + "," + Constants.LOG_BUCKET
    })
    void cleanExpiredFilesOnlyAffectsTheGivenBucket(String bucket, String otherBucket) throws Exception {
        FileLocation expired = store(bucket, "expired", 8);
        FileLocation recent = store(bucket, "recent", 6);
        FileLocation expiredInOtherBucket = store(otherBucket, "expired", 8);

        fetchService().get().cleanExpiredFiles(bucket, 7);

        assertFalse(exists(expired), "expired file of the given bucket should be deleted");
        assertTrue(exists(recent), "file within the retention period should be kept");
        assertTrue(exists(expiredInOtherBucket), "file of another bucket should be kept");
    }

    /**
     * 泰语环境使用佛历，年份多 543 年
     */
    @Test
    void cleanExpiredFilesDoesNotDependOnLocale() throws Exception {
        FileLocation expired = store(Constants.LOG_BUCKET, "expired", 8);
        FileLocation recent = store(Constants.LOG_BUCKET, "recent", 6);

        Locale originalLocale = Locale.getDefault();
        Locale originalDisplayLocale = Locale.getDefault(Locale.Category.DISPLAY);
        Locale originalFormatLocale = Locale.getDefault(Locale.Category.FORMAT);
        Locale.setDefault(Locale.forLanguageTag("th-TH"));
        try {
            fetchService().get().cleanExpiredFiles(Constants.LOG_BUCKET, 7);
        } finally {
            Locale.setDefault(originalLocale);
            Locale.setDefault(Locale.Category.DISPLAY, originalDisplayLocale);
            Locale.setDefault(Locale.Category.FORMAT, originalFormatLocale);
        }

        assertFalse(exists(expired));
        assertTrue(exists(recent));
    }

    private FileLocation store(String bucket, String name, int daysAgo) throws Exception {
        File file = new File(tempDir, name);
        FileUtils.writeStringToFile(file, name, StandardCharsets.UTF_8);
        FileLocation location = new FileLocation().setBucket(bucket).setName(name);
        fetchService().get().store(new StoreRequest().setFileLocation(location).setLocalFile(file));

        // store 固定写入当前时间，直接改库模拟旧文件
        try (Connection con = DriverManager.getConnection(jdbcUrl(), H2_USERNAME, "");
             PreparedStatement pst = con.prepareStatement("update powerjob_files set gmt_modified = ? where bucket = ? and name = ?")) {
            pst.setTimestamp(1, new Timestamp(DateUtils.addDays(new Date(), -daysAgo).getTime()));
            pst.setString(2, bucket);
            pst.setString(3, name);
            assertEquals(1, pst.executeUpdate());
        }
        return location;
    }

    private boolean exists(FileLocation location) throws Exception {
        return fetchService().get().fetchFileMeta(location).isPresent();
    }
}
