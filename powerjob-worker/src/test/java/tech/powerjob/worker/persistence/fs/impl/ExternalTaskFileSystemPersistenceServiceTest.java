package tech.powerjob.worker.persistence.fs.impl;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.deser.DeserializationProblemHandler;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.serialize.JsonUtils;
import tech.powerjob.worker.persistence.fs.FsService;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author Echo009
 * @since 2027/01/01
 */
class ExternalTaskFileSystemPersistenceServiceTest {

    /**
     * For example if there isn't enough memory. At this moment, the tasks have already been read from the file.
     */
    @Test
    void tasksAreNotLostIfAnErrorOccursWhileTheyAreParsed() throws Exception {
        try (ExternalTaskFileSystemPersistenceService service = new ExternalTaskFileSystemPersistenceService(1L, false)) {
            FsService file = (FsService) field(ExternalTaskFileSystemPersistenceService.class, "pendingFsService").get(service);
            file.writeLine("[{\"taskId\":\"0.1\",\"unknown\":1}]");
            file.writeLine("[{\"taskId\":\"0.2\"}]");
            JsonMapper mapper = (JsonMapper) field(JsonUtils.class, "JSON_MAPPER").get(null);
            mapper.addHandler(new DeserializationProblemHandler() {
                @Override
                public boolean handleUnknownProperty(DeserializationContext context, JsonParser parser, JsonDeserializer<?> deserializer, Object bean, String name) {
                    throw new Error("expected");
                }
            });
            try {
                assertThrows(Error.class, service::readPendingTask);
            } finally {
                mapper.clearProblemHandlers();
            }

            assertEquals("0.1", service.readPendingTask().get(0).getTaskId());
            assertEquals("0.2", service.readPendingTask().get(0).getTaskId());
            assertTrue(service.readPendingTask().isEmpty());
        }
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
