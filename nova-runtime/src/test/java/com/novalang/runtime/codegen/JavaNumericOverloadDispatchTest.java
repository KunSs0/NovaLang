package com.novalang.runtime.codegen;

import com.novalang.runtime.CompiledNova;
import com.novalang.runtime.Nova;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("Java 数值重载端到端分派测试（编译模式与解释模式）")
class JavaNumericOverloadDispatchTest {

    public static final class VectorFixture {
        private final double magnitude;

        public VectorFixture(double magnitude) {
            this.magnitude = magnitude;
        }

        public String multiply(int factor) {
            return "int:" + factor;
        }

        public String multiply(float factor) {
            return "float:" + factor;
        }

        public String multiply(double factor) {
            return "double:" + factor;
        }

        public String multiply(VectorFixture other) {
            return "vec:" + (this.magnitude * other.magnitude);
        }

        public double onlyDouble(double value) {
            return value * 2.0;
        }

        public float onlyFloat(float value) {
            return value * 2.0f;
        }

        public Double boxedDouble(Double value) {
            return value == null ? null : value + 1.0;
        }
    }

    public static final class MathFixture {
        public static String abs(int v) {
            return "int:" + Math.abs(v);
        }

        public static String abs(long v) {
            return "long:" + Math.abs(v);
        }

        public static String abs(float v) {
            return "float:" + Math.abs(v);
        }

        public static String abs(double v) {
            return "double:" + Math.abs(v);
        }
    }

    @ParameterizedTest(name = "isolated={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("编译模式：同一动态调用点交替传入 Double/Float/Int/Long/Vector 等实参均准确命中重载")
    void compiledDynamicCallSiteDispatchesVectorMultiplyOverloads(boolean isolated) {
        String source = "fun scale(vec, factor) { return vec.multiply(factor) }\n"
                + "fun scaleFromConfig(vec, cfg) {\n"
                + "    val speedMult = cfg[\"speed\"] ?: 1.0\n"
                + "    return vec.multiply(speedMult)\n"
                + "}\n"
                + "fun widenDouble(vec, value) { return vec.onlyDouble(value) }\n"
                + "fun narrowFloat(vec, value) { return vec.onlyFloat(value) }\n"
                + "fun boxed(vec, value) { return vec.boxedDouble(value) }\n";

        CompiledNova compiled = new Nova().compileToBytecode(source, "numeric-overload-dispatch.nova");
        compiled.run();

        VectorFixture vec = new VectorFixture(3.0);
        Object[] args = {
                Double.valueOf(1.22),
                Float.valueOf(0.5f),
                Integer.valueOf(4),
                new VectorFixture(2.0),
                Long.valueOf(7L),
                Short.valueOf((short) 2),
                Double.valueOf(2.5)
        };
        String[] expected = {
                "double:1.22",
                "float:0.5",
                "int:4",
                "vec:6.0",
                "float:7.0",
                "int:2",
                "double:2.5"
        };

        for (int i = 0; i < args.length; i++) {
            Object actual = isolated
                    ? compiled.callIsolated("scale", Collections.emptyMap(), vec, args[i])
                    : compiled.call("scale", vec, args[i]);
            assertEquals(expected[i], actual);
        }

        Map<String, Object> cfg = new HashMap<String, Object>();
        cfg.put("speed", Double.valueOf(1.35));
        Object configResult = isolated
                ? compiled.callIsolated("scaleFromConfig", Collections.emptyMap(), vec, cfg)
                : compiled.call("scaleFromConfig", vec, cfg);
        assertEquals("double:1.35", configResult);

        Object defaultResult = isolated
                ? compiled.callIsolated("scaleFromConfig", Collections.emptyMap(), vec, Collections.emptyMap())
                : compiled.call("scaleFromConfig", vec, Collections.emptyMap());
        assertEquals("double:1.0", defaultResult);

        assertEquals(10.0, isolated
                ? compiled.callIsolated("widenDouble", Collections.emptyMap(), vec, Integer.valueOf(5))
                : compiled.call("widenDouble", vec, Integer.valueOf(5)));
        assertEquals(2.5f, isolated
                ? compiled.callIsolated("narrowFloat", Collections.emptyMap(), vec, Double.valueOf(1.25))
                : compiled.call("narrowFloat", vec, Double.valueOf(1.25)));
        assertEquals(4.0, isolated
                ? compiled.callIsolated("boxed", Collections.emptyMap(), vec, Integer.valueOf(3))
                : compiled.call("boxed", vec, Integer.valueOf(3)));
        assertNull(isolated
                ? compiled.callIsolated("boxed", Collections.emptyMap(), vec, (Object) null)
                : compiled.call("boxed", vec, (Object) null));
    }

    @Test
    @DisplayName("编译模式：静态数值重载经 import java / import static / javaClass 均精准匹配")
    void compiledStaticNumericOverloadsMatchExactType() {
        String owner = "com.novalang.runtime.codegen.JavaNumericOverloadDispatchTest.MathFixture";
        String source = "import java " + owner + "\n"
                + "import static " + owner + ".abs\n"
                + "val M = javaClass(\"" + owner.replace(".MathFixture", "\\$MathFixture") + "\")\n"
                + "fun viaClass(v) { return MathFixture.abs(v) }\n"
                + "fun viaStatic(v) { return abs(v) }\n"
                + "fun viaJavaClass(v) { return M.abs(v) }\n";

        CompiledNova compiled = new Nova().compileToBytecode(source, "static-numeric-overload.nova");
        compiled.run();

        Object[] inputs = {Double.valueOf(-1.5), Float.valueOf(-2.5f), Integer.valueOf(-3), Long.valueOf(-4L)};
        String[] expected = {"double:1.5", "float:2.5", "int:3", "long:4"};

        for (int i = 0; i < inputs.length; i++) {
            assertEquals(expected[i], compiled.call("viaClass", inputs[i]));
            assertEquals(expected[i], compiled.call("viaStatic", inputs[i]));
            assertEquals(expected[i], compiled.call("viaJavaClass", inputs[i]));
        }
    }

    @Test
    @DisplayName("解释模式：Java 数值重载与宽化/窄化调用与编译模式保持一致")
    void interpreterDispatchesNumericOverloadsConsistently() {
        Nova nova = new Nova();
        nova.defineVal("vec", new VectorFixture(4.0));
        nova.defineVal("other", new VectorFixture(2.0));

        assertEquals("double:1.22", nova.eval("vec.multiply(1.22)"));
        assertEquals("float:0.5", nova.eval("vec.multiply(0.5f)"));
        assertEquals("int:3", nova.eval("vec.multiply(3)"));
        assertEquals("vec:8.0", nova.eval("vec.multiply(other)"));
        assertEquals(10.0, nova.eval("vec.onlyDouble(5)"));
        assertEquals(2.5f, nova.eval("vec.onlyFloat(1.25)"));
    }
}
