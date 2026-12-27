package com.novalang.runtime.resolution;

import com.novalang.runtime.NovaCallable;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Shared Java overload-selection rules used by both compile-time semantic
 * analysis and runtime reflective dispatch.
 */
public final class JavaOverloadResolver {

    private JavaOverloadResolver() {}

    public static Method selectBestMethod(List<Method> candidates, boolean isStatic, Class<?>[] argTypes) {
        if (candidates == null || candidates.isEmpty()) return null;
        List<Method> matches = new ArrayList<Method>();

        for (Method method : candidates) {
            if (isStatic != Modifier.isStatic(method.getModifiers())) continue;
            if (!method.isVarArgs() && isCompatible(method.getParameterTypes(), argTypes)) {
                matches.add(method);
            }
        }
        if (matches.isEmpty()) {
            for (Method method : candidates) {
                if (isStatic != Modifier.isStatic(method.getModifiers())) continue;
                if (method.isVarArgs() && isVarArgsCompatible(method.getParameterTypes(), argTypes)) {
                    matches.add(method);
                }
            }
        }
        if (matches.isEmpty()) {
            for (Method method : candidates) {
                if (isStatic != Modifier.isStatic(method.getModifiers())) continue;
                if (!method.isVarArgs() && isCompatibleWithNarrowing(method.getParameterTypes(), argTypes)) {
                    matches.add(method);
                }
            }
        }
        if (matches.isEmpty()) return null;
        if (matches.size() == 1) return matches.get(0);
        return selectMostSpecific(matches, argTypes);
    }

    public static Constructor<?> selectBestConstructor(List<Constructor<?>> candidates, Class<?>[] argTypes) {
        if (candidates == null || candidates.isEmpty()) return null;
        List<Constructor<?>> matches = new ArrayList<Constructor<?>>();

        for (Constructor<?> ctor : candidates) {
            if (!ctor.isVarArgs() && isCompatible(ctor.getParameterTypes(), argTypes)) {
                matches.add(ctor);
            }
        }
        if (matches.isEmpty()) {
            for (Constructor<?> ctor : candidates) {
                if (ctor.isVarArgs() && isVarArgsCompatible(ctor.getParameterTypes(), argTypes)) {
                    matches.add(ctor);
                }
            }
        }
        if (matches.isEmpty()) {
            for (Constructor<?> ctor : candidates) {
                if (!ctor.isVarArgs() && isCompatibleWithNarrowing(ctor.getParameterTypes(), argTypes)) {
                    matches.add(ctor);
                }
            }
        }
        if (matches.isEmpty()) return null;
        if (matches.size() == 1) return matches.get(0);
        return selectMostSpecificCtor(matches, argTypes);
    }

    public static boolean isVarArgsCompatible(Class<?>[] paramTypes, Class<?>[] argTypes) {
        int fixedCount = paramTypes.length - 1;
        if (argTypes.length < fixedCount) return false;
        for (int i = 0; i < fixedCount; i++) {
            if (!isAssignable(paramTypes[i], argTypes[i])) return false;
        }
        if (argTypes.length == paramTypes.length && isAssignable(paramTypes[fixedCount], argTypes[fixedCount])) {
            return true;
        }
        Class<?> componentType = paramTypes[fixedCount].getComponentType();
        for (int i = fixedCount; i < argTypes.length; i++) {
            if (argTypes[i] != null && !isAssignable(componentType, argTypes[i])) return false;
        }
        return true;
    }

    public static Object[] packVarArgs(Class<?>[] paramTypes, Object[] args) {
        int fixedCount = paramTypes.length - 1;
        if (args.length == paramTypes.length && args[fixedCount] != null
                && paramTypes[fixedCount].isInstance(args[fixedCount])) {
            return args;
        }
        Class<?> componentType = paramTypes[fixedCount].getComponentType();
        Object varArray = java.lang.reflect.Array.newInstance(componentType, args.length - fixedCount);
        for (int i = fixedCount; i < args.length; i++) {
            java.lang.reflect.Array.set(varArray, i - fixedCount, args[i]);
        }
        Object[] packed = new Object[paramTypes.length];
        System.arraycopy(args, 0, packed, 0, fixedCount);
        packed[fixedCount] = varArray;
        return packed;
    }

    private static Method selectMostSpecific(List<Method> methods, Class<?>[] argTypes) {
        Method best = methods.get(0);
        int bestCost = matchCost(best.getParameterTypes(), best.isVarArgs(), argTypes);
        for (int i = 1; i < methods.size(); i++) {
            Method candidate = methods.get(i);
            int candidateCost = matchCost(candidate.getParameterTypes(), candidate.isVarArgs(), argTypes);
            if (candidateCost < bestCost) {
                best = candidate;
                bestCost = candidateCost;
                continue;
            }
            if (candidateCost > bestCost) {
                continue;
            }
            if (isMoreSpecific(candidate.getParameterTypes(), candidate.isVarArgs(),
                    best.getParameterTypes(), best.isVarArgs())) {
                best = candidate;
                continue;
            }
            if (Arrays.equals(candidate.getParameterTypes(), best.getParameterTypes())
                    && isPreferredMethod(candidate, best)) {
                best = candidate;
            }
        }
        return best;
    }

    /**
     * javac 为协变返回值生成的 bridge 方法与真实方法拥有相同参数签名。
     * 反射枚举顺序不稳定，必须明确偏向真实、非 synthetic 方法，再比较返回值和声明类。
     */
    private static boolean isPreferredMethod(Method candidate, Method incumbent) {
        if (candidate.isBridge() != incumbent.isBridge()) {
            return !candidate.isBridge();
        }
        if (candidate.isSynthetic() != incumbent.isSynthetic()) {
            return !candidate.isSynthetic();
        }

        Class<?> candidateReturn = candidate.getReturnType();
        Class<?> incumbentReturn = incumbent.getReturnType();
        if (!candidateReturn.equals(incumbentReturn)) {
            if (incumbentReturn.isAssignableFrom(candidateReturn)) {
                return true;
            }
            if (candidateReturn.isAssignableFrom(incumbentReturn)) {
                return false;
            }
        }

        Class<?> candidateOwner = candidate.getDeclaringClass();
        Class<?> incumbentOwner = incumbent.getDeclaringClass();
        if (!candidateOwner.equals(incumbentOwner)) {
            if (incumbentOwner.isAssignableFrom(candidateOwner)) {
                return true;
            }
            if (candidateOwner.isAssignableFrom(incumbentOwner)) {
                return false;
            }
        }
        return false;
    }

    private static Constructor<?> selectMostSpecificCtor(List<Constructor<?>> ctors, Class<?>[] argTypes) {
        Constructor<?> best = ctors.get(0);
        int bestCost = matchCost(best.getParameterTypes(), best.isVarArgs(), argTypes);
        for (int i = 1; i < ctors.size(); i++) {
            Constructor<?> candidate = ctors.get(i);
            int candidateCost = matchCost(candidate.getParameterTypes(), candidate.isVarArgs(), argTypes);
            if (candidateCost < bestCost) {
                best = candidate;
                bestCost = candidateCost;
                continue;
            }
            if (candidateCost > bestCost) {
                continue;
            }
            if (isMoreSpecific(candidate.getParameterTypes(), candidate.isVarArgs(),
                    best.getParameterTypes(), best.isVarArgs())) {
                best = candidate;
            }
        }
        return best;
    }

    /**
     * 计算给定参数签名与实际参数类型列表的匹配代价（越小越优先，与反射顺序无关）。
     * 精确匹配（含基本类型与其对应包装类）代价为 0；宽化与子类次之；Object 兜底与窄化代价最高。
     */
    public static int matchCost(Class<?>[] paramTypes, boolean varArgs, Class<?>[] argTypes) {
        int cost = varArgs ? 1000 : 0;
        if (argTypes == null) {
            return cost;
        }
        int fixedCount = varArgs ? paramTypes.length - 1 : paramTypes.length;
        int compareCount = Math.min(fixedCount, argTypes.length);
        for (int i = 0; i < compareCount; i++) {
            cost += argumentCost(paramTypes[i], argTypes[i]);
        }
        if (varArgs && paramTypes.length > 0) {
            Class<?> varParam = paramTypes[paramTypes.length - 1];
            if (argTypes.length == paramTypes.length && argTypes[fixedCount] != null
                    && varParam.isAssignableFrom(argTypes[fixedCount])) {
                cost += argumentCost(varParam, argTypes[fixedCount]);
            } else {
                Class<?> component = varParam.getComponentType();
                for (int i = fixedCount; i < argTypes.length; i++) {
                    cost += argumentCost(component, argTypes[i]);
                }
            }
        }
        return cost;
    }

    private static int argumentCost(Class<?> target, Class<?> source) {
        if (source == null) {
            return target == Object.class ? 5 : 1;
        }
        if (target == source) {
            return 0;
        }
        if (isBoxedPair(target, source)) {
            return 0;
        }
        if (source == Object.class) {
            // 编译期动态 Any 参数：不偏向某个具体重载，留给后续 isMoreSpecific 与运行期决定
            return target == Object.class ? 1 : 0;
        }
        int targetRank = numericRank(target);
        int sourceRank = numericRank(source);
        if (targetRank >= 0 && sourceRank >= 0) {
            if (targetRank == sourceRank) {
                return 0;
            }
            if (targetRank > sourceRank) {
                // 合法宽化：跨越层级越少代价越低（如 int->long 优于 int->double）
                return 1 + (targetRank - sourceRank);
            }
            // 窄化转换（如 double->float、long->int）仅在无非窄化重载时进入，代价最高
            return 20 + (sourceRank - targetRank);
        }
        if (target == Object.class) {
            return 10;
        }
        if (target.isAssignableFrom(source)) {
            return target.isInterface() ? 3 : 2;
        }
        return 15;
    }

    private static boolean isBoxedPair(Class<?> a, Class<?> b) {
        return (a == int.class && b == Integer.class) || (a == Integer.class && b == int.class)
                || (a == long.class && b == Long.class) || (a == Long.class && b == long.class)
                || (a == double.class && b == Double.class) || (a == Double.class && b == double.class)
                || (a == float.class && b == Float.class) || (a == Float.class && b == float.class)
                || (a == boolean.class && b == Boolean.class) || (a == Boolean.class && b == boolean.class)
                || (a == byte.class && b == Byte.class) || (a == Byte.class && b == byte.class)
                || (a == short.class && b == Short.class) || (a == Short.class && b == short.class)
                || (a == char.class && b == Character.class) || (a == Character.class && b == char.class);
    }

    private static int numericRank(Class<?> type) {
        if (type == byte.class || type == Byte.class) return 0;
        if (type == short.class || type == Short.class) return 1;
        if (type == int.class || type == Integer.class) return 2;
        if (type == long.class || type == Long.class) return 3;
        if (type == float.class || type == Float.class) return 4;
        if (type == double.class || type == Double.class) return 5;
        return -1;
    }

    private static boolean isMoreSpecific(Class<?>[] aParams, boolean aVarArgs,
                                          Class<?>[] bParams, boolean bVarArgs) {
        if (!aVarArgs && bVarArgs) return true;
        if (aVarArgs && !bVarArgs) return false;
        int len = Math.min(aParams.length, bParams.length);
        for (int i = 0; i < len; i++) {
            // Object is the compiler's unknown/dynamic argument marker. It
            // keeps candidates available, but must not make an Object
            // overload more specific than a concrete reference overload.
            if (aParams[i] == Object.class && bParams[i] != Object.class) {
                continue;
            }
            if (isAssignable(bParams[i], aParams[i]) && !aParams[i].equals(bParams[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCompatible(Class<?>[] paramTypes, Class<?>[] argTypes) {
        if (paramTypes.length != argTypes.length) return false;
        for (int i = 0; i < paramTypes.length; i++) {
            if (!isAssignable(paramTypes[i], argTypes[i])) return false;
        }
        return true;
    }

    private static boolean isCompatibleWithNarrowing(Class<?>[] paramTypes, Class<?>[] argTypes) {
        if (paramTypes.length != argTypes.length) return false;
        for (int i = 0; i < paramTypes.length; i++) {
            if (!isAssignableWithNarrowing(paramTypes[i], argTypes[i])) return false;
        }
        return true;
    }

    private static boolean isAssignable(Class<?> target, Class<?> source) {
        if (source == null) {
            return !target.isPrimitive();
        }
        if (target.isAssignableFrom(source)) return true;
        // Nova Any/dynamic arguments are represented as Object at compile time.
        // Their concrete class is available to the runtime resolver, so retain
        // the call for runtime overload selection instead of rejecting it here.
        if (source == Object.class) return true;
        if (target == Object.class) return true;
        if (target == short.class || target == Short.class) {
            return source == Short.class || source == short.class
                    || source == Byte.class || source == byte.class;
        }
        if (target == int.class || target == Integer.class) {
            return source == Integer.class || source == int.class
                    || source == Short.class || source == short.class
                    || source == Byte.class || source == byte.class;
        }
        if (target == long.class || target == Long.class) {
            return source == Long.class || source == long.class
                    || source == int.class || source == Integer.class
                    || source == Short.class || source == short.class
                    || source == Byte.class || source == byte.class;
        }
        if (target == float.class || target == Float.class) {
            return source == Float.class || source == float.class
                    || source == int.class || source == Integer.class
                    || source == long.class || source == Long.class
                    || source == Short.class || source == short.class
                    || source == Byte.class || source == byte.class;
        }
        if (target == double.class || target == Double.class) {
            return source == Double.class || source == double.class
                    || source == float.class || source == Float.class
                    || source == int.class || source == Integer.class
                    || source == long.class || source == Long.class
                    || source == Short.class || source == short.class
                    || source == Byte.class || source == byte.class;
        }
        if (target == boolean.class) return source == Boolean.class;
        if (target == char.class) return source == Character.class;
        if (target == byte.class || target == Byte.class) return source == Byte.class || source == byte.class;
        if (target == Boolean.class) return source == boolean.class;
        if (target == Character.class) return source == char.class;
        if (target == com.novalang.runtime.ScriptFunction.class && source != null
                && NovaCallable.class.isAssignableFrom(source)) {
            return true;
        }
        if (source != null && NovaCallable.class.isAssignableFrom(source) && isFunctionalInterface(target)) {
            int sourceArity = nativeFunctionArity(source);
            if (sourceArity >= 0) {
                for (Method method : target.getMethods()) {
                    if (Modifier.isAbstract(method.getModifiers()) && !method.isDefault()
                            && method.getDeclaringClass() != Object.class) {
                        return method.getParameterCount() == sourceArity;
                    }
                }
                return false;
            }
            return true;
        }
        if (target.isArray() && source != null && java.util.Collection.class.isAssignableFrom(source)) {
            return true;
        }
        return false;
    }

    /** 编译后的 FunctionN 实例只能适配相同参数数量的 SAM，不能隐式补齐或丢弃。 */
    private static int nativeFunctionArity(Class<?> type) {
        if (type == null) {
            return -1;
        }
        String name = type.getName();
        String prefix = "com.novalang.runtime.Function";
        if (name.startsWith(prefix) && name.length() == prefix.length() + 1) {
            char arity = name.charAt(prefix.length());
            if (arity >= '0' && arity <= '8') {
                return arity - '0';
            }
        }
        for (Class<?> parent : type.getInterfaces()) {
            int arity = nativeFunctionArity(parent);
            if (arity >= 0) {
                return arity;
            }
        }
        return nativeFunctionArity(type.getSuperclass());
    }

    private static boolean isAssignableWithNarrowing(Class<?> target, Class<?> source) {
        if (isAssignable(target, source)) return true;
        if (target == int.class || target == Integer.class) {
            return source == Long.class || source == long.class
                    || source == Double.class || source == double.class
                    || source == Float.class || source == float.class;
        }
        if (target == float.class || target == Float.class) {
            return source == Double.class || source == double.class;
        }
        if (target == short.class || target == Short.class
                || target == byte.class || target == Byte.class) {
            return source == Long.class || source == long.class
                    || source == Integer.class || source == int.class;
        }
        return false;
    }

    private static boolean isFunctionalInterface(Class<?> clazz) {
        if (clazz == null || !clazz.isInterface()) return false;
        int abstractCount = 0;
        for (Method method : clazz.getMethods()) {
            if (Modifier.isStatic(method.getModifiers())) continue;
            if (method.isDefault()) continue;
            if (isObjectMethod(method)) continue;
            if (!Modifier.isAbstract(method.getModifiers())) continue;
            abstractCount++;
            if (abstractCount > 1) return false;
        }
        return abstractCount == 1;
    }

    private static boolean isObjectMethod(Method method) {
        String name = method.getName();
        Class<?>[] params = method.getParameterTypes();
        if (params.length == 0 && ("toString".equals(name) || "hashCode".equals(name))) return true;
        return params.length == 1 && "equals".equals(name) && params[0] == Object.class;
    }
}
