package com.novalang.runtime.resolution;

import com.novalang.runtime.Function1;
import com.novalang.runtime.Function2;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Java 重载解析器的编译期未知类型与运行期具体类型回归测试。
 */
class JavaOverloadResolverTest {

    @Test
    void unknownObjectArgumentKeepsConstructorAvailableForRuntimeResolution() throws Exception {
        Constructor<?> constructor = JavaOverloadResolver.selectBestConstructor(
                Arrays.asList(OverloadFixture.class.getConstructors()),
                new Class<?>[]{Object.class});

        assertNotNull(constructor);
    }

    @Test
    void unknownObjectArgumentKeepsReferenceMethodAvailable() throws Exception {
        Method method = JavaOverloadResolver.selectBestMethod(
                Arrays.asList(OverloadFixture.class.getMethods()),
                false,
                new Class<?>[]{String.class, Object.class});

        assertNotNull(method);
        assertEquals("reference", method.getName());
    }

    @Test
    void unknownObjectArgumentKeepsPrimitiveMethodAvailable() throws Exception {
        Method method = JavaOverloadResolver.selectBestMethod(
                methodsNamed("primitive"),
                false,
                new Class<?>[]{Object.class});

        assertNotNull(method);
        assertEquals("primitive", method.getName());
    }

    @Test
    void classArgumentPrefersClassOverObjectOverload() throws Exception {
        Method method = JavaOverloadResolver.selectBestMethod(
                methodsNamed("classArgument"),
                true,
                new Class<?>[]{Class.class});

        assertNotNull(method);
        assertEquals(Class.class, method.getParameterTypes()[0]);
    }

    @Test
    void staticallyIncompatibleKnownArgumentsStillFail() throws Exception {
        Method method = JavaOverloadResolver.selectBestMethod(
                methodsNamed("primitive"),
                false,
                new Class<?>[]{String.class, Boolean.class});

        assertNull(method);
    }

    @Test
    void covariantReturnPrefersRealMethodOverCompilerBridge() {
        List<Method> methods = new ArrayList<Method>();
        for (Method method : CovariantImplementation.class.getMethods()) {
            if ("manager".equals(method.getName())) {
                methods.add(method);
            }
        }

        Method selected = JavaOverloadResolver.selectBestMethod(methods, false, new Class<?>[0]);

        assertNotNull(selected);
        assertFalse(selected.isBridge());
        assertFalse(selected.isSynthetic());
        assertEquals(DerivedManager.class, selected.getReturnType());
        assertEquals(CovariantImplementation.class, selected.getDeclaringClass());
    }

    private static List<Method> methodsNamed(String name) {
        List<Method> result = new ArrayList<Method>();
        for (Method method : OverloadFixture.class.getMethods()) {
            if (name.equals(method.getName())) {
                result.add(method);
            }
        }
        return result;
    }

    @Test
    void compiledFunctionCannotAdaptToDifferentSamArity() {
        Function2<String, String, String> function = (first, second) -> first + second;
        Method invalid = JavaOverloadResolver.selectBestMethod(
                methodsNamed("singleArgumentCallback"), true, new Class<?>[]{function.getClass()});
        assertNull(invalid);
        Method selected = JavaOverloadResolver.selectBestMethod(
                methodsNamed("callback"), true, new Class<?>[]{function.getClass()});
        assertNotNull(selected);
        assertEquals(Function2.class, selected.getParameterTypes()[0]);
    }

    @Test
    void doubleArgumentAlwaysSelectsDoubleOverloadRegardlessOfCandidateOrder() throws Exception {
        Method intMethod = NumericOverloadFixture.class.getMethod("multiply", int.class);
        Method floatMethod = NumericOverloadFixture.class.getMethod("multiply", float.class);
        Method doubleMethod = NumericOverloadFixture.class.getMethod("multiply", double.class);

        List<List<Method>> orders = Arrays.asList(
                Arrays.asList(intMethod, floatMethod, doubleMethod),
                Arrays.asList(doubleMethod, floatMethod, intMethod),
                Arrays.asList(floatMethod, doubleMethod, intMethod),
                Arrays.asList(intMethod, doubleMethod, floatMethod)
        );

        for (List<Method> order : orders) {
            Method forDouble = JavaOverloadResolver.selectBestMethod(order, false, new Class<?>[]{Double.class});
            Method forFloat = JavaOverloadResolver.selectBestMethod(order, false, new Class<?>[]{Float.class});
            Method forInt = JavaOverloadResolver.selectBestMethod(order, false, new Class<?>[]{Integer.class});
            Method forLong = JavaOverloadResolver.selectBestMethod(order, false, new Class<?>[]{Long.class});

            assertNotNull(forDouble);
            assertEquals(double.class, forDouble.getParameterTypes()[0]);
            assertNotNull(forFloat);
            assertEquals(float.class, forFloat.getParameterTypes()[0]);
            assertNotNull(forInt);
            assertEquals(int.class, forInt.getParameterTypes()[0]);
            assertNotNull(forLong);
            assertEquals(float.class, forLong.getParameterTypes()[0]);
        }
    }

    @Test
    void doubleArgumentFallsBackToNarrowingOnlyWhenNoDoubleOverloadExists() throws Exception {
        Method onlyFloat = NumericOverloadFixture.class.getMethod("onlyFloat", float.class);
        Method selected = JavaOverloadResolver.selectBestMethod(
                Arrays.asList(onlyFloat), false, new Class<?>[]{Double.class});
        assertNotNull(selected);
        assertEquals(float.class, selected.getParameterTypes()[0]);
    }

    @Test
    void numericConstructorsAlwaysMatchExactPrimitiveOverloadRegardlessOfOrder() throws Exception {
        Constructor<?> intCtor = NumericOverloadFixture.class.getConstructor(int.class, int.class, int.class);
        Constructor<?> floatCtor = NumericOverloadFixture.class.getConstructor(float.class, float.class, float.class);
        Constructor<?> doubleCtor = NumericOverloadFixture.class.getConstructor(double.class, double.class, double.class);

        List<List<Constructor<?>>> orders = Arrays.asList(
                Arrays.<Constructor<?>>asList(intCtor, floatCtor, doubleCtor),
                Arrays.<Constructor<?>>asList(doubleCtor, floatCtor, intCtor),
                Arrays.<Constructor<?>>asList(floatCtor, doubleCtor, intCtor)
        );

        for (List<Constructor<?>> order : orders) {
            Constructor<?> selectedDouble = JavaOverloadResolver.selectBestConstructor(
                    order, new Class<?>[]{Double.class, Double.class, Double.class});
            Constructor<?> selectedFloat = JavaOverloadResolver.selectBestConstructor(
                    order, new Class<?>[]{Float.class, Float.class, Float.class});
            Constructor<?> selectedInt = JavaOverloadResolver.selectBestConstructor(
                    order, new Class<?>[]{Integer.class, Integer.class, Integer.class});

            assertNotNull(selectedDouble);
            assertEquals(double.class, selectedDouble.getParameterTypes()[0]);
            assertNotNull(selectedFloat);
            assertEquals(float.class, selectedFloat.getParameterTypes()[0]);
            assertNotNull(selectedInt);
            assertEquals(int.class, selectedInt.getParameterTypes()[0]);
        }
    }

    public static final class NumericOverloadFixture {

        public NumericOverloadFixture(int x, int y, int z) {
        }

        public NumericOverloadFixture(float x, float y, float z) {
        }

        public NumericOverloadFixture(double x, double y, double z) {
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

        public String onlyFloat(float factor) {
            return "onlyFloat:" + factor;
        }
    }

    public static final class OverloadFixture {

        public static void singleArgumentCallback(Function1<String, String> callback) {
        }

        public static void callback(Function1<String, String> callback) {
        }

        public static void callback(Function2<String, String, String> callback) {
        }

        public OverloadFixture(Object value) {
        }

        public OverloadFixture(String value) {
        }

        public String reference(String value, Object extra) {
            return "reference";
        }

        public String reference(String value, Integer extra) {
            return "reference-integer";
        }

        public String primitive(int value) {
            return "primitive";
        }

        public String primitive(String value) {
            return "primitive-string";
        }

        public static String classArgument(Class<?> value) {
            return "class";
        }

        public static String classArgument(Object value) {
            return "object";
        }
    }

    public interface BaseManager {
    }

    public static final class DerivedManager implements BaseManager {
    }

    public interface ManagerProvider {
        BaseManager manager();
    }

    public static final class CovariantImplementation implements ManagerProvider {
        @Override
        public DerivedManager manager() {
            return new DerivedManager();
        }
    }
}
