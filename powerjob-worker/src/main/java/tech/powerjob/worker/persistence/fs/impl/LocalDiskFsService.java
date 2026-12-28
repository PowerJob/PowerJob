package tech.powerjob.worker.persistence.fs.impl;

import com.google.common.io.ByteStreams;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import tech.powerjob.common.utils.CommonUtils;
import tech.powerjob.worker.common.utils.PowerFileUtils;
import tech.powerjob.worker.persistence.fs.FsService;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * 本地磁盘
 *
 * @author tjq
 * @since 2024/2/22
 */
@Slf4j
public class LocalDiskFsService implements FsService {

    private static final String WORKSPACE_PATH = PowerFileUtils.workspace() + "/fs/" + CommonUtils.genUUID() + "/";

    private static final String FILE_NAME_PATTERN = "%s.powerjob";

    private final File file;
    private final RandomAccessFile writer;

    private final BufferedReader bufferedReader;

    @SneakyThrows
    public LocalDiskFsService(String keyword) {
        String fileName = String.format(FILE_NAME_PATTERN, keyword);
        String filePath = WORKSPACE_PATH.concat(fileName);

        this.file = new File(filePath);
        FileUtils.createParentDirectories(file);

        this.writer = new RandomAccessFile(file, "rw");
        // 清空可能残留的内容
        this.writer.setLength(0);
        this.bufferedReader = newReader(new FileInputStream(file));

        log.info("[LocalDiskFsService] new LocalDiskFsService successfully, path: {}", filePath);
    }

    /**
     * 按行写数据，线程不安全，考虑到此处不用太在意性能，直接 synchronized
     * @param content 内容
     * @throws IOException 异常
     */
    @Override
    public synchronized void writeLine(String content) throws IOException {
        long position = writer.getFilePointer();
        try {
            writer.write(content.concat("\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // 可能已经写入了一部分（比如磁盘写满），需要清除，否则会和下一行连在一起，两行都无法解析
            writer.setLength(position);
            throw e;
        }
    }

    /**
     * 按行读数据，线程不安全，考虑到此处不用太在意性能，直接 synchronized
     * @return 内容
     * @throws IOException 异常
     */
    @Override
    public synchronized String readLine() throws IOException {
        return bufferedReader.readLine();
    }

    @Override
    public void readAllLines(Consumer<String> consumer) throws IOException {
        // 可能耗时较长，不能阻塞写入，因此只读取开始时已经完整写入的部分
        long size = writtenSize();
        try (BufferedReader reader = newReader(ByteStreams.limit(new FileInputStream(file), size))) {
            String line;
            while ((line = reader.readLine()) != null) {
                consumer.accept(line);
            }
        }
    }

    private synchronized long writtenSize() throws IOException {
        return writer.getFilePointer();
    }

    /**
     * 固定使用 UTF-8，不能依赖系统默认编码，否则可能丢失中文
     */
    private static BufferedReader newReader(InputStream inputStream) {
        // 关闭 BufferedReader 时，会一并关闭它所包装的流
        return new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8));
    }

    /**
     * 需要等待正在进行的写入结束，否则文件描述符可能被其他文件复用，剩余内容会写入那个文件
     */
    @Override
    public synchronized void close() {

        CommonUtils.executeIgnoreException(() -> {
            if (writer != null) {
                writer.close();
            }
        });

        CommonUtils.executeIgnoreException(() -> {
            if (bufferedReader != null) {
                bufferedReader.close();
            }
        });

        CommonUtils.executeIgnoreException(() -> {
            boolean delete = file.delete();
            log.info("[LocalDiskFsService] delete file[{}] result: {}", file, delete);
        });
    }
}
