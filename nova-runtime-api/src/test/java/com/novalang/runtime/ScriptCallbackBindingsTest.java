package com.novalang.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ScriptCallbackBindingsTest {
    private final ScriptCallbackScope scope = new ScriptCallbackScope();

    private ScriptCallback bind(Function0<Object> body) {
        try (ScriptCallbackContexts.ContextHandle ignored = ScriptCallbackContexts.install(scope)) {
            return ScriptCallbacks.bind(body);
        }
    }

    @AfterEach
    void close() {
        NovaScriptContext.clear();
        scope.close();
    }

    @Test
    void captureIsShallowAndInvocationWritesArePrivate() {
        Map<String, Object> live = new HashMap<>();
        Object token = new Object();
        live.put("token", token);
        live.put("value", "captured");
        live.put("nullable", null);
        live.put("fn", (Function0<String>) () -> "base");
        NovaScriptContext.initDirect(live);
        ExtensionRegistry registry = new ExtensionRegistry();
        NovaScriptContext.setExtensionRegistry(registry);
        ScriptCallback callback = bind(() -> {
            NovaScriptContext ctx = NovaScriptContext.requireReceiver();
            assertSame(registry, NovaScriptContext.getExtensionRegistry());
            assertSame(token, ctx.getMember("token"));
            assertTrue(ctx.hasMember("nullable"));
            assertFalse(ctx.hasMember("local"));
            assertEquals("base", NovaScriptContext.call("fn"));
            Object initial = NovaScriptContext.get("value");
            assertEquals(initial, ctx.getMember("value"));
            assertTrue(ctx.hasMember("value"));
            ctx.setMember("fn", (Function0<String>) () -> "override");
            assertEquals("override", NovaScriptContext.call("fn"));
            NovaScriptContext.set("value", null);
            NovaScriptContext.defineVal("local", 5);
            assertNull(ctx.getMember("value"));
            assertEquals(5, ctx.getMember("local"));
            Map<String, Object> exported = NovaScriptContext.getAll();
            assertEquals(5, exported.size());
            assertTrue(exported.containsKey("value"));
            assertNull(exported.get("value"));
            assertNull(exported.get("nullable"));
            exported.clear();
            assertTrue(ctx.hasMember("value"));
            return initial;
        });
        NovaScriptContext.set("value", "changed");
        assertEquals("changed", live.get("value"));
        assertNull(callback.invokeWithBindings(Collections.singletonMap("value", null)));
        assertEquals("event", callback.invokeWithBindings(Collections.singletonMap("value", "event")));
        assertEquals("captured", callback.invoke());
        assertEquals("changed", NovaScriptContext.get("value"));
        assertFalse(live.containsKey("local"));
    }

    @Test
    void nestedCaptureFreezesOverridesAndRestoresCallerOnFailure() {
        NovaScriptContext.init(Collections.singletonMap("root", 1));
        NovaScriptContext root = NovaScriptContext.current();
        ScriptCallback outer = bind(() -> {
            NovaScriptContext ctx = NovaScriptContext.current();
            ctx.setMember("local", 2);
            ScriptCallback nested = bind(() -> {
                assertEquals(1, NovaScriptContext.get("root"));
                assertEquals(2, NovaScriptContext.get("local"));
                assertEquals(3, NovaScriptContext.get("event"));
                NovaScriptContext.set("local", 42);
                throw new IllegalArgumentException("nested");
            });
            ctx.setMember("local", 4);
            assertThrows(IllegalArgumentException.class, nested::invoke);
            assertSame(ctx, NovaScriptContext.current());
            assertEquals(4, ctx.getMember("local"));
            return nested;
        });
        ScriptCallback nested = (ScriptCallback) outer.invokeWithBindings(Collections.singletonMap("event", 3));
        assertThrows(IllegalArgumentException.class, nested::invoke);
        assertSame(root, NovaScriptContext.current());
        scope.close();
        assertThrows(IllegalStateException.class, nested::invoke);
    }

    @Test
    void concurrentFirstWritesToPropagatedContextArePreserved() throws Exception {
        NovaScriptContext.init(Collections.singletonMap("root", 42));
        ScriptCallback callback = bind(NovaScriptContext::current);
        NovaScriptContext shared = (NovaScriptContext) callback.invoke();
        int workers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        Future<?>[] writes = new Future<?>[workers];
        try {
            for (int i = 0; i < workers; i++) {
                String key = "worker" + i;
                writes[i] = pool.submit(() -> {
                    NovaScriptContext.setCurrent(shared);
                    try {
                        ready.countDown();
                        assertTrue(ready.await(5, TimeUnit.SECONDS));
                        NovaScriptContext.set(key, NovaScriptContext.get("root"));
                    } finally {
                        NovaScriptContext.clear();
                    }
                    return null;
                });
            }
            for (Future<?> write : writes) {
                write.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        NovaScriptContext other = (NovaScriptContext) callback.invoke();
        assertNotSame(shared, other);
        for (int i = 0; i < workers; i++) {
            assertEquals(42, shared.getMember("worker" + i));
            assertFalse(other.hasMember("worker" + i));
        }
    }
}
