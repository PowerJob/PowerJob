package tech.powerjob.common.utils;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.*;


/**
 * Java 语言相关的工具测试
 *
 * @author tjq
 * @since 2022/10/23
 */
class JavaUtilsTest {

    @Test
    void readsTheVersionOfAJar() {
        String version = JavaUtils.determinePackageVersion(LoggerFactory.class);
        assertNotNull(version);
        assertTrue(version.matches("\\d+(\\.\\d+)+.*"), version);
    }

    /**
     * 在 IDE 里运行时，类从目录加载，没有版本号
     */
    @Test
    void classLoadedFromADirectoryHasNoVersion() {
        assertEquals("UNKNOWN", JavaUtils.determinePackageVersion(JavaUtilsTest.class));
    }
}
