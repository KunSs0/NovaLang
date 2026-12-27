package com.novalang.runtime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("NovaDynamic / NovaBootstrap 数值重载解析、Filter 与多态内联缓存测试")
class NovaDynamicNumericOverloadTest {

    public static final class VectorLike {
        private final double value;

        public VectorLike(double value) {
            this.value = value;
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

        public String multiply(VectorLike other) {
            return "vec:" + (this.value * other.value);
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

        public long onlyLong(long value) {
            return value + 10L;
        }

        public String scaleTags(double factor, String... tags) {
            return factor + ":" + String.join(",", tags);
        }

        public String namedScale(double scale, float offset) {
            return "df:" + scale + "+" + offset;
        }

        public String namedScale(int scale, int offset) {
            return "ii:" + scale + "+" + offset;
        }
    }

    public static final class StaticMathLike {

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

        public static float onlyStaticFloat(float v) {
            return v + 0.5f;
        }
    }

    /** 模拟 NovaJavaClass：toJavaValue() 返回底层 Class 对象。 */
    private static final class FakeJavaClassValue extends AbstractNovaValue {
        private final Class<?> target;

        private FakeJavaClassValue(Class<?> target) {
            this.target = target;
        }

        @Override
        public String getTypeName() {
            return "JavaClass";
        }

        @Override
        public Object toJavaValue() {
            return target;
        }
    }

    @Test
    @DisplayName("VectorLike.multiply(Double/Float/Integer/VectorLike) 精准匹配对应重载不触发 Double->Float 强转异常")
    void instanceNumericOverloadsMatchExactType() {
        VectorLike vector = new VectorLike(3.0);

        assertEquals("double:1.22", NovaDynamic.invoke1(vector, "multiply", Double.valueOf(1.22)));
        assertEquals("float:0.5", NovaDynamic.invoke1(vector, "multiply", Float.valueOf(0.5f)));
        assertEquals("int:4", NovaDynamic.invoke1(vector, "multiply", Integer.valueOf(4)));
        assertEquals("vec:6.0", NovaDynamic.invoke1(vector, "multiply", new VectorLike(2.0)));
    }

    @Test
    @DisplayName("同一 CallSite 交替传入多种参数类型时，多态 Guard 与 Megamorphic 退化均正确分派")
    void bootstrapCallSiteHandlesPolymorphicOverloadArguments() throws Throwable {
        MethodType callSiteType = MethodType.methodType(Object.class, Object.class, Object.class);
        CallSite callSite = NovaBootstrap.bootstrapInvoke(MethodHandles.lookup(), "multiply", callSiteType);
        MethodHandle invoker = callSite.dynamicInvoker();
        VectorLike vector = new VectorLike(2.0);

        // 连续 6 种不同参数类型，覆盖 PIC 缓存命中、未命中重建与超过 MAX_PIC_DEPTH 后的 megamorphic 全路径
        assertEquals("double:1.22", invoker.invokeWithArguments(vector, Double.valueOf(1.22)));
        assertEquals("double:0.84", invoker.invokeWithArguments(vector, Double.valueOf(0.84)));
        assertEquals("float:1.5", invoker.invokeWithArguments(vector, Float.valueOf(1.5f)));
        assertEquals("int:3", invoker.invokeWithArguments(vector, Integer.valueOf(3)));
        assertEquals("vec:10.0", invoker.invokeWithArguments(vector, new VectorLike(5.0)));
        assertEquals("float:7.0", invoker.invokeWithArguments(vector, Long.valueOf(7L)));
        assertEquals("int:2", invoker.invokeWithArguments(vector, Short.valueOf((short) 2)));
        // 退化后再次调用原有类型仍然准确
        assertEquals("double:2.5", invoker.invokeWithArguments(vector, Double.valueOf(2.5)));
    }

    @Test
    @DisplayName("MethodHandle 数值 Filter 支持合法宽化、装箱空值与唯一窄化重载")
    void numericFiltersSupportWideningBoxedNullAndNarrowingFallback() throws Throwable {
        VectorLike vector = new VectorLike(1.0);

        // Int / Long / Float 宽化调用 double 形参
        assertEquals(10.0, NovaDynamic.invoke1(vector, "onlyDouble", Integer.valueOf(5)));
        assertEquals(14.0, NovaDynamic.invoke1(vector, "onlyDouble", Long.valueOf(7L)));
        assertEquals(3.0, NovaDynamic.invoke1(vector, "onlyDouble", Float.valueOf(1.5f)));

        // Int 宽化调用 long 形参
        assertEquals(15L, NovaDynamic.invoke1(vector, "onlyLong", Integer.valueOf(5)));

        // 仅有 float 形参时，传 Double 经窄化回退 + adaptToFloat 安全执行
        assertEquals(2.5f, NovaDynamic.invoke1(vector, "onlyFloat", Double.valueOf(1.25)));

        // 装箱 Double 参数支持 Integer 宽化与 null
        assertEquals(4.0, NovaDynamic.invoke1(vector, "boxedDouble", Integer.valueOf(3)));
        assertNull(NovaDynamic.invoke1(vector, "boxedDouble", null));

        // 经 invokedynamic CallSite 验证单重载方法接收多种 Number 子类不崩
        CallSite doubleSite = NovaBootstrap.bootstrapInvoke(
                MethodHandles.lookup(), "onlyDouble", MethodType.methodType(Object.class, Object.class, Object.class));
        assertEquals(6.0, doubleSite.dynamicInvoker().invokeWithArguments(vector, Integer.valueOf(3)));
        assertEquals(5.0, doubleSite.dynamicInvoker().invokeWithArguments(vector, Double.valueOf(2.5)));
        assertEquals(8.0, doubleSite.dynamicInvoker().invokeWithArguments(vector, Float.valueOf(4.0f)));
    }

    @Test
    @DisplayName("静态重载方法（如 Math.abs）经 NovaDynamic 与 NovaBootstrap 穿透调用精准匹配各数值类型")
    void staticNumericOverloadsMatchExactTypeAcrossDynamicAndBootstrap() throws Throwable {
        // NovaDynamic 直接调用静态方法
        assertEquals("double:1.5", NovaDynamic.invoke1(StaticMathLike.class, "abs", Double.valueOf(-1.5)));
        assertEquals("float:2.5", NovaDynamic.invoke1(StaticMathLike.class, "abs", Float.valueOf(-2.5f)));
        assertEquals("int:3", NovaDynamic.invoke1(StaticMathLike.class, "abs", Integer.valueOf(-3)));
        assertEquals("long:4", NovaDynamic.invoke1(StaticMathLike.class, "abs", Long.valueOf(-4L)));
        assertEquals(2.0f, NovaDynamic.invoke1(StaticMathLike.class, "onlyStaticFloat", Double.valueOf(1.5)));

        // NovaBootstrap 通过 NovaJavaClass 穿透调用同一 CallSite 交替传不同数值类型
        FakeJavaClassValue mathClass = new FakeJavaClassValue(StaticMathLike.class);
        CallSite absSite = NovaBootstrap.bootstrapInvoke(
                MethodHandles.lookup(), "abs", MethodType.methodType(Object.class, Object.class, Object.class));
        MethodHandle invoker = absSite.dynamicInvoker();

        assertEquals("double:3.25", invoker.invokeWithArguments(mathClass, Double.valueOf(-3.25)));
        assertEquals("float:1.25", invoker.invokeWithArguments(mathClass, Float.valueOf(-1.25f)));
        assertEquals("int:9", invoker.invokeWithArguments(mathClass, Integer.valueOf(-9)));
        assertEquals("long:12", invoker.invokeWithArguments(mathClass, Long.valueOf(-12L)));
    }

    @Test
    @DisplayName("数值前导参数的 varargs 方法在挂载数值 Filter 后仍保持 varargs 打包能力")
    void numericFilterPreservesVarargsCollector() {
        VectorLike vector = new VectorLike(1.0);

        assertEquals("3.0:a,b", NovaDynamic.invoke3(vector, "scaleTags", Integer.valueOf(3), "a", "b"));
        assertEquals("1.5:", NovaDynamic.invoke1(vector, "scaleTags", Float.valueOf(1.5f)));
    }

    @Test
    @DisplayName("invokeWithNamedArgs 对数值重载按精确类型选型并支持窄化转换")
    void namedArgsDispatchRespectsNumericOverloadsAndFilters() {
        VectorLike vector = new VectorLike(1.0);

        // 两个参数都传 Double，第二个参数 offset 需要 Double -> float 窄化转换
        Object doubleFloat = NovaDynamic.invokeWithNamedArgs(
                vector, "namedScale",
                new Object[]{Double.valueOf(1.5), Double.valueOf(2.5)},
                "named:2:");
        assertEquals("df:1.5+2.5", doubleFloat);

        // 两个参数都传 Integer，精确命中 (int, int) 重载
        Object intInt = NovaDynamic.invokeWithNamedArgs(
                vector, "namedScale",
                new Object[]{Integer.valueOf(2), Integer.valueOf(4)},
                "named:2:");
        assertEquals("ii:2+4", intInt);
    }
}
