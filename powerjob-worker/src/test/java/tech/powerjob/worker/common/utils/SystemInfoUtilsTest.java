package tech.powerjob.worker.common.utils;

import com.google.common.io.Resources;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.model.SystemMetrics;

import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The metrics must not depend on the default locale, many of them use a decimal comma
 *
 * @author Echo009
 * @since 2027/01/01
 */
class SystemInfoUtilsTest {

    private final Locale originalLocale = Locale.getDefault(Locale.Category.FORMAT);

    @AfterEach
    void restoreLocale() {
        Locale.setDefault(Locale.Category.FORMAT, originalLocale);
    }

    @Test
    void metricsDoNotDependOnLocale() throws Exception {
        for (String tag : new String[]{"en-US", "de-DE", "fr-FR", "ru-RU", "hi-IN-u-nu-deva"}) {
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag(tag));
            SystemMetrics metrics = (SystemMetrics) loadAgain().getMethod("getSystemMetrics").invoke(null);

            assertEquals(totalDiskInGB(), metrics.getDiskTotal(), tag);
            assertTrue(metrics.getJvmMemoryUsage() > 0 && metrics.getJvmMemoryUsage() <= 1, () -> tag + ": " + metrics);
        }
    }

    /**
     * The format is created when the class is initialized, which may have happened in another test, so every locale needs a new copy of the class
     */
    private static Class<?> loadAgain() throws Exception {
        byte[] bytes = Resources.toByteArray(SystemInfoUtils.class.getResource("SystemInfoUtils.class"));
        return new ClassLoader(SystemInfoUtils.class.getClassLoader()) {
            Class<?> define() {
                return defineClass(SystemInfoUtils.class.getName(), bytes, 0, bytes.length);
            }
        }.define();
    }

    private static double totalDiskInGB() {
        long total = 0;
        for (File root : File.listRoots()) {
            total += root.getTotalSpace();
        }
        return new BigDecimal(total / 1024.0 / 1024 / 1024).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }
}
