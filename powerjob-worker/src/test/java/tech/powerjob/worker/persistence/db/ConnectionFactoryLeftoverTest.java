package tech.powerjob.worker.persistence.db;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.powerjob.common.PowerJobDKey;
import tech.powerjob.worker.common.constants.StoreStrategy;

import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A worker which is killed can not delete its database, so the next one has to. GitHub#1173
 *
 * @author Echo009
 * @since 2026/12/29
 */
class ConnectionFactoryLeftoverTest {

    @TempDir
    Path workspace;

    private final List<ConnectionFactory> started = new ArrayList<>();
    private String previousWorkspace;

    @BeforeEach
    void setUp() {
        previousWorkspace = System.getProperty(PowerJobDKey.WORKER_WORK_SPACE);
        System.setProperty(PowerJobDKey.WORKER_WORK_SPACE, workspace.toString());
    }

    @AfterEach
    void tearDown() throws Exception {
        for (ConnectionFactory connectionFactory : started) {
            shutdown(connectionFactory);
        }
        if (previousWorkspace == null) {
            System.clearProperty(PowerJobDKey.WORKER_WORK_SPACE);
        } else {
            System.setProperty(PowerJobDKey.WORKER_WORK_SPACE, previousWorkspace);
        }
    }

    @Test
    void onlyUnusedDatabasesAreDeleted() throws Exception {
        File leftover = database("leftover", 61);
        File justCreated = database("just-created", 50);
        Path unknown = Files.createDirectories(workspace.resolve("h2/unknown"));
        Files.write(unknown.resolve("other.txt"), new byte[1]);
        ConnectionFactory running = start(StoreStrategy.DISK);
        File used = usedDatabase();
        age(used, 61);

        ConnectionFactory next = start(StoreStrategy.DISK);

        assertFalse(leftover.getParentFile().exists());
        assertTrue(justCreated.exists());
        assertTrue(Files.exists(unknown.resolve("other.txt")));
        assertTrue(used.exists());
        // Otherwise the next worker of another process deletes it.
        assertTrue(isLocked(used), "the lock of a running worker is lost");
        execute(running);
        execute(next);
    }

    @Test
    void databaseOfAnotherProcessIsNotDeleted() throws Exception {
        File used = database("used", 61);
        Process other = lock(used, "hold");
        try {
            assertEquals('L', other.getInputStream().read());

            start(StoreStrategy.DISK);
            assertTrue(used.exists());
        } finally {
            other.destroyForcibly().waitFor();
        }

        start(StoreStrategy.DISK);
        assertFalse(used.exists());
    }

    @Test
    void databaseInMemoryDoesNotTouchTheDisk() throws Exception {
        File leftover = database("leftover", 61);

        execute(start(StoreStrategy.MEMORY));

        assertTrue(leftover.exists());
    }

    private ConnectionFactory start(StoreStrategy strategy) {
        ConnectionFactory connectionFactory = new ConnectionFactory();
        started.add(connectionFactory);
        connectionFactory.initDatasource(strategy);
        return connectionFactory;
    }

    private static void shutdown(ConnectionFactory connectionFactory) throws Exception {
        Field field = ConnectionFactory.class.getDeclaredField("dataSource");
        field.setAccessible(true);
        HikariDataSource dataSource = (HikariDataSource) field.get(connectionFactory);
        dataSource.close();
        // The database stays open without connections, and SHUTDOWN closes the connection as well.
        DriverManager.getConnection(dataSource.getJdbcUrl()).createStatement().execute("SHUTDOWN");
    }

    private static void execute(ConnectionFactory connectionFactory) throws Exception {
        try (Connection connection = connectionFactory.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE test (id INT)");
            statement.execute("INSERT INTO test VALUES (1)");
        }
    }

    /**
     * Only another process can find out.
     */
    private static boolean isLocked(File file) throws Exception {
        Process process = lock(file, "try");
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return process.exitValue() == Locker.ALREADY_LOCKED;
    }

    private static Process lock(File file, String mode) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        return new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "-cp", classpath, Locker.class.getName(), file.getPath(), mode)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    public static final class Locker {

        private static final int ALREADY_LOCKED = 42;

        public static void main(String[] args) throws Exception {
            try (RandomAccessFile file = new RandomAccessFile(args[0], "rw"); FileLock lock = file.getChannel().tryLock()) {
                if (lock == null) {
                    System.exit(ALREADY_LOCKED);
                }
                if (args[1].equals("hold")) {
                    System.out.print('L');
                    System.out.flush();
                    Thread.sleep(TimeUnit.MINUTES.toMillis(1));
                }
            }
        }
    }

    private File database(String name, int minutes) throws Exception {
        Path directory = Files.createDirectories(workspace.resolve("h2").resolve(name));
        File file = Files.write(directory.resolve("powerjob_worker_db.mv.db"), new byte[4096]).toFile();
        age(file, minutes);
        return file;
    }

    /**
     * @return the file of the only real database
     */
    private File usedDatabase() {
        File[] directories = workspace.resolve("h2").toFile().listFiles(directory -> directory.getName().length() >= 32);
        assertNotNull(directories);
        assertEquals(1, directories.length);
        return new File(directories[0], "powerjob_worker_db.mv.db");
    }

    private static void age(File file, int minutes) {
        assertTrue(file.setLastModified(System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(minutes)));
    }
}
