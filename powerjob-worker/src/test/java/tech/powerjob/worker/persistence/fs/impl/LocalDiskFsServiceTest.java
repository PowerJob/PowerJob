package tech.powerjob.worker.persistence.fs.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import tech.powerjob.worker.common.utils.PowerFileUtils;

import java.io.*;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author Echo009
 * @since 2026/12/27
 */
class LocalDiskFsServiceTest {

    private static final int LENGTH_OF_LONG_LINE = 500_000;

    @TempDir
    Path directory;

    @Test
    void textDoesNotDependOnTheDefaultCharset() throws Exception {
        List<String> lines = writeAndRead(Collections.emptyList(), "US-ASCII");

        assertEquals(Arrays.asList("第一行", "500000 characters", "第三行"), lines);
    }

    /**
     * The long line exceeds the maximum size of the file, so only a part of it is written. The same happens if the disk is full.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void nothingIsLeftOfALineWhichCannotBeWritten() throws Exception {
        List<String> lines = writeAndRead(Arrays.asList("sh", "-c", "ulimit -f 200 && exec \"$@\"", "sh"), "UTF-8");

        assertEquals(Arrays.asList("第一行", "第三行"), lines);
    }

    /**
     * The file of an earlier run may still be there.
     */
    @Test
    void fileIsEmptyAtTheBeginning() throws Exception {
        try (LocalDiskFsService old = new LocalDiskFsService("same")) {
            old.writeLine("old");
            try (LocalDiskFsService file = new LocalDiskFsService("same")) {
                assertNull(file.readLine());
            }
        }
    }

    @Test
    void linesCanBeWrittenWhileOthersAreBeingRead() throws Exception {
        try (LocalDiskFsService file = new LocalDiskFsService("concurrent")) {
            file.writeLine("first");
            List<String> lines = new ArrayList<>();

            file.readAllLines(line -> {
                lines.add(line);
                if (line.equals("first")) {
                    CompletableFuture<Void> written = CompletableFuture.runAsync(() -> write(file, "second"));
                    assertDoesNotThrow(() -> written.get(5, TimeUnit.SECONDS));
                }
            });

            assertEquals(Collections.singletonList("first"), lines);
        }
    }

    /**
     * Another thread may be writing it at this moment.
     */
    @Test
    void lineIsNotReadBeforeItIsComplete() throws Exception {
        String keyword = UUID.randomUUID().toString();
        try (LocalDiskFsService file = new LocalDiskFsService(keyword)) {
            file.writeLine("first");
            Files.write(find(keyword), "a part of the".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
            List<String> lines = new ArrayList<>();

            file.readAllLines(lines::add);

            assertEquals(Collections.singletonList("first"), lines);
        }
    }

    /**
     * It is longer than the buffer, so a part of it has already been read when the failure occurs.
     */
    @Test
    void wholeLineIsReadAgainAfterAFailure() throws Exception {
        String longLine = String.join("", Collections.nCopies(5000, "第二行"));
        try (LocalDiskFsService file = new LocalDiskFsService("read-again")) {
            for (String line : Arrays.asList("第一行", longLine, "第三行")) {
                file.writeLine(line);
            }
            AtomicInteger reads = new AtomicInteger();
            InputStream input = new FilterInputStream(new FileInputStream((File) field("file").get(file))) {
                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (reads.incrementAndGet() == 5) {
                        throw new IOException("Input/output error");
                    }
                    return super.read(b, off, len);
                }
            };
            field("bufferedReader").set(file, new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8)));

            assertEquals("第一行", file.readLine());
            assertThrows(IOException.class, file::readLine);

            assertEquals(longLine, file.readLine());
            assertEquals("第三行", file.readLine());
            assertNull(file.readLine());
        }
    }

    /**
     * For example if the disk can't be written at all for a while. Neither this part nor the next line may be damaged by it.
     */
    @Test
    void incompleteLineIsRemovedLaterIfThisFailsAtFirst() throws Exception {
        try (LocalDiskFsService file = new LocalDiskFsService("remove-later")) {
            file.writeLine("first");
            file.writeLine("second");
            File path = (File) field("file").get(file);
            ((Closeable) field("writer").get(file)).close();
            AtomicBoolean broken = new AtomicBoolean(true);
            RandomAccessFile writer = new RandomAccessFile(path, "rw") {
                @Override
                public void write(byte[] b) throws IOException {
                    super.write(b, 0, broken.get() ? b.length / 2 : b.length);
                    failIfBroken();
                }

                @Override
                public void setLength(long newLength) throws IOException {
                    failIfBroken();
                    super.setLength(newLength);
                }

                private void failIfBroken() throws IOException {
                    if (broken.get()) {
                        throw new IOException("Input/output error");
                    }
                }
            };
            writer.seek(path.length());
            field("writer").set(file, writer);

            assertThrows(IOException.class, () -> file.writeLine("this can't be written"));
            // The reader fetches as much as possible in advance.
            assertEquals("first", file.readLine());
            assertEquals("second", file.readLine());
            assertNull(file.readLine());

            broken.set(false);
            file.writeLine("short");

            assertEquals("short", file.readLine());
            assertEquals("first\nsecond\nshort\n".length(), path.length());
        }
    }

    private static Field field(String name) throws Exception {
        Field field = LocalDiskFsService.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Path find(String keyword) throws IOException {
        try (Stream<Path> files = Files.walk(Paths.get(PowerFileUtils.workspace()))) {
            return files.filter(e -> e.getFileName().toString().startsWith(keyword)).findFirst().orElseThrow(FileNotFoundException::new);
        }
    }

    private static void write(LocalDiskFsService file, String line) {
        try {
            file.writeLine(line);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * This needs a JVM of its own, because neither the default charset nor the maximum size of files can be changed later.
     */
    private List<String> writeAndRead(List<String> shell, String defaultCharset) throws Exception {
        Path result = directory.resolve("result.txt");
        List<String> command = new ArrayList<>(shell);
        command.addAll(Arrays.asList(Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "-Dfile.encoding=" + defaultCharset,
                "-Duser.home=" + directory, "-cp", System.getProperty("java.class.path"), LocalDiskFsServiceTest.class.getName(), result.toString()));

        Process process = new ProcessBuilder(command).inheritIO().start();

        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        return Files.readAllLines(result);
    }

    public static void main(String[] args) throws IOException {
        char[] longLine = new char[LENGTH_OF_LONG_LINE];
        Arrays.fill(longLine, 'x');
        List<String> lines = new ArrayList<>();
        try (LocalDiskFsService file = new LocalDiskFsService("test")) {
            for (String line : Arrays.asList("第一行", new String(longLine), "第三行")) {
                try {
                    file.writeLine(line);
                } catch (IOException e) {
                    System.out.println(e.getMessage());
                }
            }
            file.readAllLines(line -> lines.add(shorten(line)));
            // Both ways of reading have to return the same.
            for (String line : lines) {
                assertEquals(line, shorten(file.readLine()));
            }
        }
        Files.write(Paths.get(args[0]), lines);
    }

    private static String shorten(String line) {
        return line.length() > 10 ? line.length() + " characters" : line;
    }
}
