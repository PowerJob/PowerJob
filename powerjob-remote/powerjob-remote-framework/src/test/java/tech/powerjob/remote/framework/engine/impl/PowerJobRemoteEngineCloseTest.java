package tech.powerjob.remote.framework.engine.impl;

import org.junit.jupiter.api.Test;
import tech.powerjob.remote.framework.cs.CSInitializer;

import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PowerJobRemoteEngineCloseTest {

    @Test
    void closesSafelyBeforeInitialization() {
        PowerJobRemoteEngine engine = new PowerJobRemoteEngine();
        assertDoesNotThrow(engine::close);
        assertDoesNotThrow(engine::close);
    }

    @Test
    void stillDelegatesCloseToAnInitializedEngine() throws Exception {
        PowerJobRemoteEngine engine = new PowerJobRemoteEngine();
        AtomicInteger closes = new AtomicInteger();
        initializer(engine, closingWith(closes::incrementAndGet));
        engine.close();
        assertEquals(1, closes.get());
    }

    @Test
    void preservesTheInitializerCloseFailure() throws Exception {
        PowerJobRemoteEngine engine = new PowerJobRemoteEngine();
        IOException failure = new IOException("close failed");
        initializer(engine, closingWith(() -> {
            throw failure;
        }));
        assertSame(failure, assertThrows(IOException.class, engine::close));
    }

    /**
     * A proxy, not a subclass: if CSInitializerFactory doesn't find a type by its name, it instantiates every subclass on the classpath, tests included, and fails if one has no default constructor.
     */
    private static CSInitializer closingWith(Closeable action) {
        return (CSInitializer) Proxy.newProxyInstance(CSInitializer.class.getClassLoader(), new Class<?>[]{CSInitializer.class},
                (proxy, method, args) -> {
                    assertEquals("close", method.getName());
                    action.close();
                    return null;
                });
    }

    private static void initializer(PowerJobRemoteEngine engine, CSInitializer initializer) throws Exception {
        Field field = PowerJobRemoteEngine.class.getDeclaredField("csInitializer");
        field.setAccessible(true);
        field.set(engine, initializer);
    }
}
