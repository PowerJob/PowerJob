package tech.powerjob.server.core.container;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import tech.powerjob.common.model.GitRepoInfo;
import tech.powerjob.common.serialize.JsonUtils;
import tech.powerjob.server.common.constants.ContainerSourceType;
import tech.powerjob.server.extension.dfs.DFsService;
import tech.powerjob.server.persistence.remote.model.ContainerInfoDO;

import javax.websocket.RemoteEndpoint;
import javax.websocket.Session;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * The user has to see that the build failed, not that a directory is missing. GitHub#759
 *
 * @author Echo009
 * @since 2026/12/29
 */
@DisabledOnOs(OS.WINDOWS)
class ContainerBuildFailureTest {

    @TempDir
    Path directory;

    private final List<String> progress = new CopyOnWriteArrayList<>();
    private String previousMavenHome;

    @BeforeEach
    void setUp() {
        previousMavenHome = System.getProperty("maven.home");
        System.setProperty("maven.home", directory.resolve("maven").toString());
    }

    @AfterEach
    void tearDown() {
        if (previousMavenHome == null) {
            System.clearProperty("maven.home");
        } else {
            System.setProperty("maven.home", previousMavenHome);
        }
    }

    @Test
    void failedBuildIsReported() throws Exception {
        assertNull(build("echo '[ERROR] COMPILATION ERROR'\nexit 1\n"));

        assertTrue(progress.contains("[ERROR] COMPILATION ERROR"), progress.toString());
        assertTrue(lastMessage().startsWith("SYSTEM: [ERROR] maven build failed(exitCode=1)"), lastMessage());
    }

    /**
     * Maven writes to stderr if it can't be started, for example because of a wrong JAVA_HOME.
     */
    @Test
    void errorOutputIsShown() throws Exception {
        assertNull(build("echo 'JAVA_HOME is not defined correctly' >&2\nexit 1\n"));

        assertTrue(progress.contains("JAVA_HOME is not defined correctly"), progress.toString());
        assertTrue(lastMessage().startsWith("SYSTEM: [ERROR] maven build failed(exitCode=1)"), lastMessage());
    }

    /**
     * The jar of an earlier deployment is used if there is one, but a missing one must not be deployed.
     */
    @Test
    void missingMavenDoesNotEndInASuccessfulDeployment() throws Exception {
        System.setProperty("maven.home", directory.resolve("missing").toString());

        assertNull(build("exit 0\n"));

        assertTrue(progress.stream().anyMatch(x -> x.startsWith("SYSTEM: [ERROR] prepare jar file failed")), progress.toString());
        assertTrue(lastMessage().startsWith("SYSTEM: [ERROR] can't find the jar file"), lastMessage());
    }

    @Test
    void missingTargetDirectoryIsReported() throws Exception {
        assertNull(build("exit 0\n"));

        assertTrue(lastMessage().startsWith("SYSTEM: can't find packaged jar"), lastMessage());
    }

    private String lastMessage() {
        return progress.get(progress.size() - 1);
    }

    private Object build(String mavenScript) throws Exception {
        File maven = Files.createDirectories(directory.resolve("maven/bin")).resolve("mvn").toFile();
        Files.write(maven.toPath(), ("#!/bin/sh\n" + mavenScript).getBytes(StandardCharsets.UTF_8));
        assertTrue(maven.setExecutable(true));

        File repo = directory.resolve("repo").toFile();
        try (Git git = Git.init().setDirectory(repo).call()) {
            Files.write(repo.toPath().resolve("pom.xml"), "<project/>".getBytes(StandardCharsets.UTF_8));
            git.add().addFilepattern("pom.xml").call();
            git.commit().setMessage("init").setAuthor("test", "test@example.com").setCommitter("test", "test@example.com").setSign(false).call();
            GitRepoInfo info = new GitRepoInfo();
            info.setRepo(repo.toURI().toString());
            info.setBranch(git.getRepository().getBranch());

            ContainerInfoDO container = new ContainerInfoDO();
            container.setId(1L);
            container.setVersion("init");
            container.setSourceType(ContainerSourceType.Git.getV());
            container.setSourceInfo(JsonUtils.toJSONString(info));
            RemoteEndpoint.Async remote = mock(RemoteEndpoint.Async.class);
            doAnswer(call -> {
                progress.add(call.getArgument(0));
                return null;
            }).when(remote).sendText(anyString());
            Session session = mock(Session.class);
            when(session.getAsyncRemote()).thenReturn(remote);
            DFsService dfs = mock(DFsService.class);
            when(dfs.fetchFileMeta(any())).thenReturn(Optional.empty());
            ContainerService service = new ContainerService();
            ReflectionTestUtils.setField(service, "dFsService", dfs);
            return ReflectionTestUtils.invokeMethod(service, "prepareJarFile", container, session);
        }
    }
}
