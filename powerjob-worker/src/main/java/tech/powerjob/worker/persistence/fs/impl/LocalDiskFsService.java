package tech.powerjob.worker.persistence.fs.impl;

import com.google.common.base.Utf8;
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
    /**
     * 已经完整写入的行的总字节数
     */
    private long writtenSize;

    private final FileInputStream inputStream;
    /**
     * 为空时需要从 {@link #readSize} 开始重新读取
     */
    private BufferedReader bufferedReader;
    /**
     * {@link #readLine()} 已经完整读取的行的总字节数
     */
    private long readSize;

    @SneakyThrows
    public LocalDiskFsService(String keyword) {
        String fileName = String.format(FILE_NAME_PATTERN, keyword);
        String filePath = WORKSPACE_PATH.concat(fileName);

        this.file = new File(filePath);
        FileUtils.createParentDirectories(file);

        this.writer = new RandomAccessFile(file, "rw");
        // 清空可能残留的内容
        this.writer.setLength(0);
        this.inputStream = new FileInputStream(file);
        this.bufferedReader = newReader(inputStream);

        log.info("[LocalDiskFsService] new LocalDiskFsService successfully, path: {}", filePath);
    }

    /**
     * 按行写数据，线程不安全，考虑到此处不用太在意性能，直接 synchronized
     * @param content 内容
     * @throws IOException 异常
     */
    @Override
    public synchronized void writeLine(String content) throws IOException {
        byte[] line = content.concat("\n").getBytes(StandardCharsets.UTF_8);
        // 上次写入失败，并且没能清除。这部分内容可能已经读到缓冲区里，因此需要重新读取
        if (writer.getFilePointer() != writtenSize) {
            writer.setLength(writtenSize);
            bufferedReader = null;
        }
        try {
            writer.write(line);
        } catch (IOException e) {
            // 可能已经写入了一部分（比如磁盘写满），需要清除，否则会和下一行连在一起，两行都无法解析
            writer.setLength(writtenSize);
            throw e;
        }
        writtenSize += line.length;
    }

    /**
     * 按行读数据，线程不安全，考虑到此处不用太在意性能，直接 synchronized
     * @return 内容
     * @throws IOException 异常
     */
    @Override
    public synchronized String readLine() throws IOException {
        // 后面可能有没写完整的内容，不能读取
        if (readSize >= writtenSize) {
            return null;
        }
        if (bufferedReader == null) {
            inputStream.getChannel().position(readSize);
            bufferedReader = newReader(inputStream);
        }
        String line;
        try {
            line = bufferedReader.readLine();
        } catch (Throwable t) {
            // 这一行可能已经读取了一部分，下次需要从行首重新读取，否则会丢失这一部分
            bufferedReader = null;
            throw t;
        }
        if (line != null) {
            readSize += Utf8.encodedLength(line) + 1L;
        }
        return line;
    }

    @Override
    public void readAllLines(Consumer<String> consumer) throws IOException {
        // 可能耗时较长，不能阻塞写入，因此只读取开始时已经完整写入的部分
        long size = getWrittenSize();
        try (BufferedReader reader = newReader(ByteStreams.limit(new FileInputStream(file), size))) {
            String line;
            while ((line = reader.readLine()) != null) {
                consumer.accept(line);
            }
        }
    }

    private synchronized long getWrittenSize() {
        return writtenSize;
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
            if (inputStream != null) {
                inputStream.close();
            }
        });

        CommonUtils.executeIgnoreException(() -> {
            boolean delete = file.delete();
            log.info("[LocalDiskFsService] delete file[{}] result: {}", file, delete);
        });
    }
}
