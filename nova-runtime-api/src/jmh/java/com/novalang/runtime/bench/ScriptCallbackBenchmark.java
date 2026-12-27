package com.novalang.runtime.bench;

import com.novalang.runtime.Function0;
import com.novalang.runtime.NovaScriptContext;
import com.novalang.runtime.ScriptCallback;
import com.novalang.runtime.ScriptCallbackContexts;
import com.novalang.runtime.ScriptCallbackScope;
import com.novalang.runtime.ScriptCallbacks;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 只计量回调执行，排除脚本注册和捕获快照。 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class ScriptCallbackBenchmark {
    @Param({"0", "64", "512"})
    public int capturedKeys;

    @Param({"0", "1"})
    public int additionalKeys;

    private ScriptCallbackScope scope;
    private ScriptCallback callback;
    private Map<String, Object> additional;

    @Setup
    public void setup() {
        scope = new ScriptCallbackScope();
        NovaScriptContext.init(null);
        try (ScriptCallbackContexts.ContextHandle ignored = ScriptCallbackContexts.install(scope)) {
            for (int i = 0; i < capturedKeys; i++) {
                NovaScriptContext.set("key" + i, i);
            }
            callback = ScriptCallbacks.bind((Function0<Object>) () -> NovaScriptContext.current().getMember("key0"));
        } finally {
            NovaScriptContext.clear();
        }
        additional = additionalKeys == 0 ? Collections.emptyMap() : Collections.singletonMap("key0", -1);
    }

    @Benchmark
    public Object invoke() {
        return callback.invokeWithBindings(additional);
    }

    @TearDown
    public void close() {
        scope.close();
    }
}
