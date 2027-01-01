package tech.powerjob.worker.persistence.fs;

import java.io.Closeable;
import java.io.IOException;
import java.util.function.Consumer;

/**
 * FileSystemService
 *
 * @author tjq
 * @since 2024/2/22
 */
public interface FsService extends Closeable {

    void writeLine(String content) throws IOException;

    /**
     * 接着上次的位置，读取下一行。读取失败后可以再次调用，仍然读取同一行
     */
    String readLine() throws IOException;

    /**
     * 从头读取所有行，可以重复调用，不影响 {@link #readLine()} 的位置
     */
    void readAllLines(Consumer<String> consumer) throws IOException;
}
