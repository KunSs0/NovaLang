package com.novalang.ir.lowering;

import com.novalang.ir.JavaClassLookup;
import com.novalang.compiler.NovaTypeNames;
import com.novalang.compiler.analysis.types.JavaTypeDescriptor;
import com.novalang.compiler.analysis.types.JavaTypeOracle;
import com.novalang.compiler.ast.AstNode;
import com.novalang.compiler.ast.Modifier;
import com.novalang.compiler.ast.SourceLocation;
import com.novalang.compiler.ast.expr.*;
import com.novalang.compiler.ast.expr.Literal.LiteralKind;
import com.novalang.compiler.ast.decl.DestructuringEntry;
import com.novalang.compiler.ast.stmt.*;
import com.novalang.ir.hir.*;
import com.novalang.ir.hir.decl.*;
import com.novalang.ir.hir.expr.*;
import com.novalang.ir.hir.stmt.*;
import com.novalang.compiler.hirtype.*;
import com.novalang.ir.mir.*;
import com.novalang.ir.profile.NovaCompileProfile;
import com.novalang.runtime.resolution.MethodNameCanonicalizer;
import com.novalang.runtime.resolution.MethodSemantics;
import com.novalang.runtime.resolution.JavaOverloadResolver;
import com.novalang.runtime.resolution.StdlibMethodResolver;
import com.novalang.runtime.host.JavaExtensionDescriptor;
import com.novalang.runtime.host.JavaFunctionDescriptor;
import com.novalang.runtime.host.JavaTypes;
import com.novalang.runtime.stdlib.BuiltinModuleExports;
import com.novalang.runtime.stdlib.StdlibRegistry;
import org.objectweb.asm.Type;

import java.lang.ref.WeakReference;
import java.util.*;

/**
 * HIR → MIR 降级。
 * 将结构化控制流（IfStmt, HirLoop, ForStmt 等）转换为 CFG（BasicBlock + Terminator）。
 */
public class HirToMirLowering {

    /** Object 类的方法名集合（scopeReceiver 上总是可用，不应被 StdlibRegistry 全局函数遮蔽） */
    private static final Set<String> OBJECT_METHOD_NAMES;
    static {
        Set<String> names = new HashSet<>();
        for (java.lang.reflect.Method m : Object.class.getMethods()) {
            names.add(m.getName());
        }
        OBJECT_METHOD_NAMES = Collections.unmodifiableSet(names);
    }

    private final Set<String> topLevelFunctionNames = new HashSet<>();
    private final Set<String> classNames = new HashSet<>();
    private final Set<String> objectNames = new HashSet<>();
    /** 当前编译单元声明或生成、但尚未输出为字节码的 Nova 类型。 */
    private final Set<String> unemittedNovaTypeNames = new HashSet<>();
    // val x by lazy { ... } 的内联懒加载信息: varName → [lambdaLocal, cacheLocal, doneLocal]
    private final Map<String, int[]> lazyVarLocals = new HashMap<>();
    private final Set<String> interfaceNames = new HashSet<>();
    /** 外部已知类型名（仅供 typeToInternalName 使用，不参与方法分派） */
    private final Set<String> externalTypeNames = new HashSet<>();
    private final Set<String> enumClassNames = new HashSet<>();
    /** typealias 映射: 别名 → 目标类型（HirType） */
    private final Map<String, HirType> typeAliasMap = new HashMap<>();
    // 类实现的接口列表: className → [interfaceName, ...]
    private final Map<String, List<String>> classInterfaceMap = new HashMap<>();
    private String moduleClassName = "$Module";
    private String currentPackagePrefix = "";

    // 接收者 Lambda 内联编译上下文（buildString / buildList / buildMap / buildSet）
    private StdlibRegistry.ReceiverLambdaInfo currentReceiverLambda;
    private int receiverLocalIndex = -1;

    // 匿名对象支持
    private String currentEnclosingClassName;
    private int anonymousClassCounter;
    private final Map<String, String> anonymousOuterOwners = new HashMap<>();
    private final Set<String> generatedLambdaNames = new HashSet<>();

    /** 设置匿名类计数器初始值（用于跨 evalRepl 避免类名冲突） */
    public void setAnonymousClassCounterBase(int base) { this.anonymousClassCounter = base; }
    /** 获取当前计数器值（lowering 完成后读取，供下次调用使用） */
    public int getAnonymousClassCounter() { return anonymousClassCounter; }

    /**
     * 获取接口覆写在 JVM 层面无法满足的冲突说明。
     * <p>降级完成后由编译管线读取；非空表示生成的类会缺失接口方法实现，必须中止编译。</p>
     *
     * @return 冲突说明列表，按类声明顺序排列
     */
    public List<String> getOverrideConflicts() { return overrideConflicts; }
    private final List<MirClass> additionalClasses = new ArrayList<>();

    // 扩展函数注册: methodName → ownerClass (internal name)
    private final Map<String, String> extensionMethods = new HashMap<>();
    // 扩展函数描述符: methodName → JVM descriptor (使用原始类型)
    private final Map<String, String> extensionDescriptors = new HashMap<>();
    // 当前正在降级的函数的类型参数名（用于 lowerTypeCheck 保留 reified 类型参数名）
    private Set<String> currentFunctionTypeParams = Collections.emptySet();

    // Nova 类/接口方法描述符: className → (methodName → typed JVM descriptor)
    private final Map<String, Map<String, String>> novaMethodDescs = new HashMap<>();
    /** Nova 类静态方法名集合（如 companion object 合并方法）: className → Set<methodName> */
    private final Map<String, Set<String>> novaStaticMethodNames = new HashMap<>();
    /** Nova 类/接口的同名方法候选描述符，供降级阶段按实参类型选择。 */
    private final Map<String, Map<String, List<String>>> novaMethodOverloadDescs = new HashMap<>();
    // Nova 类/接口方法声明返回类型: className → (methodName → MIR type)
    // JVM 方法描述符会将引用类型统一擦除为 Object，此表保留脚本声明中的精确引用类型。
    private final Map<String, Map<String, MirType>> novaMethodReturnTypes = new HashMap<>();
    // 继承链方法描述符缓存: "owner#methodName" → descriptor（null 用 "" 标记）
    private final Map<String, String> inheritedDescCache = new HashMap<>();
    // Nova 类继承关系: className → superClassName（仅 Nova 类，非 java/lang/Object）
    private final Map<String, String> classSuperClass = new HashMap<>();
    private final Map<String, String> javaSuperClassNames = new HashMap<>();
    // 顶层函数描述符: funcName → typed JVM descriptor
    private final Map<String, String> topLevelFuncDescs = new HashMap<>();
    // 顶层函数声明: funcName → HirFunction（用于默认参数填充）
    private final Map<String, HirFunction> topLevelFunctionDecls = new HashMap<>();
    // 类构造器声明: className → 主构造器 HirFunction
    private final Map<String, HirFunction> classConstructorDecls = new HashMap<>();
    // 类全部构造器声明: className → 构造器列表（主构造器 + 次级构造器，用于命名参数与默认参数匹配）
    private final Map<String, List<HirFunction>> classAllConstructorDecls = new HashMap<>();
    // 局部函数声明: funcName → HirFunction（用于嵌套函数默认参数填充）
    private final Map<String, HirFunction> localFunctionDecls = new HashMap<>();
    // 每个 MIR 函数中可作为接收者 lambda 调用的局部变量索引。
    // 不能仅按名称识别：普通局部变量与成员方法同名时，不应被错误降级为 $ScopeCall。
    private final Map<MirFunction, Set<Integer>> scopeCallableLocals =
            new IdentityHashMap<MirFunction, Set<Integer>>();
    // 类字段名: className → Set<fieldName>（用于区分字段调用和方法调用）
    private final Map<String, Set<String>> classFieldNames = new HashMap<>();
    // 接口覆写无法用同一个 JVM 方法满足时的冲突说明，降级结束后由编译管线统一报错
    private final List<String> overrideConflicts = new ArrayList<>();
    // 类注解数据: className → List<HirAnnotation>（用于运行时 .annotations 访问）
    private final Map<String, List<HirAnnotation>> classAnnotationData = new HashMap<>();

    // Java import 映射: 简单名 → JVM 内部名（如 "System" → "java/lang/System"）
    private final Map<String, String> javaImports = new HashMap<>();

    // Java static import 映射: 简单名 → 全限定成员名（如 "max" → "java.lang.Math.max"）
    private final Map<String, String> staticImports = new HashMap<>();
    // Java static wildcard import 类名（点分格式）
    private final List<String> staticWildcardImports = new ArrayList<>();

    // javaClass() 常量传播: 变量名 → JVM 内部名（如 "Integer" → "java/lang/Integer"）
    // val X = javaClass("java.lang.Integer") 时记录，后续 X.FIELD/X.method() 直接静态解析
    private final Map<String, String> javaClassBindings = new HashMap<>();

    // Java 方法查找缓存: "className#methodName#argCount" → Method
    private final Map<String, java.lang.reflect.Method> javaMethodCache = new HashMap<>();
    private List<JavaExtensionDescriptor> javaExtensions = Collections.emptyList();

    // try-finally 上下文栈：内层到外层的 finally 块，用于 return/throw 路径上内联 finally
    private final Deque<AstNode> finallyStack = new ArrayDeque<>();

    // 嵌套 lambda 捕获栈：追踪外层 lambda 的捕获变量，用于多层嵌套闭包的捕获分析
    private final Deque<Set<String>> lambdaCaptureStack = new ArrayDeque<>();
    // 深度收集标志：捕获分析时递归进入嵌套 lambda body 收集变量引用
    private boolean deepVarRefCollection = false;

    // 自定义属性访问器注册: "className:fieldName" → true
    private final Set<String> customGetters = new HashSet<>();
    private final Set<String> customSetters = new HashSet<>();

    // 循环上下文栈：break/continue 跳转目标
    private final Deque<LoopContext> loopStack = new ArrayDeque<>();
    /**
     * 表达式降级递归深度。
     *
     * <p>仅统计最外层表达式，避免嵌套表达式的阶段耗时被重复累加。</p>
     */
    private int expressionProfileDepth;

    /**
     * 参数列表降级递归深度。
     *
     * <p>避免嵌套调用的参数阶段重复累加。</p>
     */
    private int argumentProfileDepth;

    // 块作用域深度：>0 时跳过 $ENV|defineVal/defineVar（块内变量仅通过寄存器访问）
    private int blockScopeDepth = 0;

    // 按函数隔离的词法作用域与可变捕获装箱状态，避免兄弟块/遮蔽块同名局部变量串槽
    private final Map<MirFunction, FunctionScopeState> functionScopes = new IdentityHashMap<>();

    private static final class FunctionScopeState {
        final Deque<Map<String, Integer>> scopes = new ArrayDeque<>();
        final Map<Integer, Integer> boxedLocalByOrigIndex = new HashMap<>();
        final Set<Integer> topLevelVarLocalIndices = new HashSet<>();
        final Set<String> boxedCaptureFields = new HashSet<>();
        final Set<String> localCaptureFields = new HashSet<>();

        FunctionScopeState() {
            scopes.push(new HashMap<String, Integer>());
        }
    }

    private FunctionScopeState scopeState(MirBuilder builder) {
        MirFunction function = builder.getFunction();
        FunctionScopeState state = functionScopes.get(function);
        if (state == null) {
            state = new FunctionScopeState();
            functionScopes.put(function, state);
        }
        return state;
    }

    private void pushLocalScope(MirBuilder builder) {
        scopeState(builder).scopes.push(new HashMap<String, Integer>());
    }

    private void popLocalScope(MirBuilder builder) {
        Deque<Map<String, Integer>> scopes = scopeState(builder).scopes;
        if (scopes.size() > 1) {
            scopes.pop();
        }
    }

    private void bindLocal(MirBuilder builder, String name, int localIndex) {
        if (name != null) {
            scopeState(builder).scopes.peek().put(name, localIndex);
        }
    }

    private int resolveVisibleLocal(String name, MirBuilder builder) {
        if (name == null) {
            return -1;
        }
        FunctionScopeState state = functionScopes.get(builder.getFunction());
        if (state == null) {
            return -1;
        }
        for (Map<String, Integer> scope : state.scopes) {
            Integer index = scope.get(name);
            if (index != null) {
                return index;
            }
        }
        return -1;
    }

    // 扩展属性信息（由 MirInterpreter 注册到解释器）
    private final List<MirModule.ExtensionPropertyInfo> extensionPropertyInfos = new ArrayList<>();
    private final Map<String, HirField> scriptExtensionProperties = new LinkedHashMap<>();
    private final List<MirModule.ExtensionFunctionInfo> extensionFunctionInfos = new ArrayList<>();

    // 内置模块函数：函数名 → "jvmOwner|jvmMethodName|jvmDescriptor"
    private final Map<String, String> builtinModuleFunctions = new HashMap<>();
    private final Map<String, MirType> builtinModuleFunctionReturnTypes = new HashMap<>();

    // JSR-223 脚本模式：未解析变量通过 NovaScriptContext 读取，main() 返回 Object
    private boolean scriptMode = false;
    // scriptMode main 函数中通过 defineVar 导出到 $ENV 的 var 名称（兼容旧路径）
    private final Set<String> scriptExportedVars = new HashSet<>();
    // 顶层变量 → $Module 静态字段（名称 → 是否 val）
    private final Map<String, Boolean> topLevelFieldNames = new LinkedHashMap<>();
    // 顶层变量声明类型（名称 → HIR 类型，供跨编译组保留泛型签名）
    private final Map<String, HirType> topLevelFieldTypes = new LinkedHashMap<>();
    // 解释器模式：生成解释器友好的 MIR（不做方法别名转换、不生成 NovaDynamic 等 JVM 辅助类调用）
    /** @deprecated interpreterMode 已统一消除，所有 MIR 生成路径不再区分解释器/编译器 */
    @Deprecated
    private boolean interpreterMode = false;

    public void setScriptMode(boolean scriptMode) {
        this.scriptMode = scriptMode;
    }

    public void setInterpreterMode(boolean interpreterMode) {
        this.interpreterMode = interpreterMode;
    }

    public void setJavaTypes(JavaTypes javaTypes, String namespace) {
        if (javaTypes == null) {
            javaExtensions = Collections.emptyList();
            return;
        }
        javaExtensions = javaTypes.resolveNamespace(namespace).getExtensions();
    }

    /** 脚本上下文 owner（统一使用 JVM 类名，StaticMethodDispatcher 已处理两种格式） */
    private String scriptContextOwner() {
        return "com/novalang/runtime/NovaScriptContext";
    }

    private static final class LoopContext {
        final String label;       // nullable
        final int headerBlockId;  // continue 跳转目标
        final int exitBlockId;    // break 跳转目标
        LoopContext(String label, int headerBlockId, int exitBlockId) {
            this.label = label;
            this.headerBlockId = headerBlockId;
            this.exitBlockId = exitBlockId;
        }
    }

    // Java 类型解析
    private static final String[] JAVA_PREFIXES = {
        "", "java.lang.", "java.util.", "java.io.",
        "java.util.concurrent.", "java.util.function."
    };
    /**
     * 跨 lowering 实例共享 Java 类型解析结果。
     *
     * <p>Workspace 每次重载都会创建新的 Generation ClassLoader。缓存同时登记
     * 当前上下文及其父加载器，使新 Generation 能复用宿主插件 ClassLoader 的结果；
     * 弱引用避免缓存反向持有已销毁的 Generation。</p>
     */
    private static final Map<ClassLoader, Map<String, SharedJavaTypeResolution>> SHARED_JAVA_TYPE_CACHE =
            Collections.synchronizedMap(new WeakHashMap<ClassLoader, Map<String, SharedJavaTypeResolution>>());
    private final Map<String, Class<?>> javaTypeCache = new HashMap<>();

    private static final class SharedJavaTypeResolution {
        private final WeakReference<Class<?>> javaClass;

        private SharedJavaTypeResolution(Class<?> javaClass) {
            this.javaClass = javaClass == null ? null : new WeakReference<Class<?>>(javaClass);
        }

        private Class<?> getJavaClass() {
            return javaClass == null ? null : javaClass.get();
        }

        private boolean isNegative() {
            return javaClass == null;
        }
    }

    /**
     * Nova 方法名 → Java 方法名别名解析。
     */
    private String resolveMethodAlias(String methodName) {
        return MethodNameCanonicalizer.canonicalName(methodName);
    }

    /** 基本类型 → 对应的装箱类型 owner，用于 StdlibRegistry 扩展方法查找 */
    private static String primitiveToBoxedOwner(MirType type) {
        switch (type.getKind()) {
            case CHAR:    return "java/lang/Character";
            case INT:     return "java/lang/Integer";
            case LONG:    return "java/lang/Long";
            case DOUBLE:  return "java/lang/Double";
            case FLOAT:   return "java/lang/Float";
            case BOOLEAN: return "java/lang/Boolean";
            default:      return "java/lang/Object";
        }
    }

    private Class<?> resolveJavaClass(String name) {
        long profileStart = NovaCompileProfile.start();
        try {
            return resolveJavaClassImpl(name);
        } finally {
            NovaCompileProfile.add("hir-to-mir.java.resolve", profileStart);
        }
    }

    private Class<?> resolveJavaClassImpl(String name) {
        String importedName = javaImports.get(name);
        if (importedName == null) {
            String qualifiedName = name.replace('/', '.');
            int separator = qualifiedName.indexOf('.');
            if (separator > 0) {
                String importedOwner = javaImports.get(qualifiedName.substring(0, separator));
                if (importedOwner != null) {
                    importedName = importedOwner + qualifiedName.substring(separator);
                }
            }
        }
        // 已声明的 Nova 类型优先于宿主 Java 类型；当前编译单元或依赖模块已经
        // 知道该类型时，继续 Class.forName 只会对每个前缀制造一次失败探测。
        if (importedName == null && isKnownNovaTypeName(name)) {
            NovaCompileProfile.increment("hir-to-mir.java.known-nova");
            return null;
        }
        if (javaTypeCache.containsKey(name)) {
            NovaCompileProfile.increment("hir-to-mir.java.local-cache-hit");
            return javaTypeCache.get(name);
        }
        String javaName = importedName != null
                ? importedName.replace('/', '.')
                : name.replace('/', '.');
        // 限定名通常来自 Java 外层类的嵌套路径；未限定名可能是尚未输出的 Nova 类，
        // 不能跨 lowering 缓存失败结果。
        boolean cacheNegativeResolution = importedName != null || javaName.indexOf('.') >= 0;
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        Class<?> localClass = tryLoadLocalJavaClass(javaName, contextLoader);
        if (localClass != null) {
            NovaCompileProfile.increment("hir-to-mir.java.local-load");
            javaTypeCache.put(name, localClass);
            cacheResolvedJavaType(contextLoader, javaName, localClass);
            return localClass;
        }
        ClassLoader effectiveLoader = contextLoader != null
                ? contextLoader
                : HirToMirLowering.class.getClassLoader();
        if (importedName != null && effectiveLoader instanceof JavaClassLookup) {
            ClassLoader parentLoader = effectiveLoader.getParent();
            if (parentLoader != null) {
                effectiveLoader = parentLoader;
            }
        }
        SharedJavaTypeResolution sharedResolution = findSharedJavaType(
                effectiveLoader, javaName, cacheNegativeResolution);
        if (sharedResolution != null) {
            Class<?> sharedClass = sharedResolution.getJavaClass();
            if (sharedClass != null) {
                NovaCompileProfile.increment("hir-to-mir.java.shared-hit");
                javaTypeCache.put(name, sharedClass);
                return sharedClass;
            }
            if (sharedResolution.isNegative() && cacheNegativeResolution) {
                NovaCompileProfile.increment("hir-to-mir.java.shared-negative");
                javaTypeCache.put(name, null);
                return null;
            }
        }

        ClassLoader loader = effectiveLoader;
        String[] prefixes = javaName.indexOf('.') >= 0
                ? new String[]{""}
                : JAVA_PREFIXES;
        NovaCompileProfile.increment("hir-to-mir.java.probe");
        for (String prefix : prefixes) {
            String candidate = prefix + javaName;
            while (candidate != null) {
                try {
                    Class<?> cls = Class.forName(candidate, false, loader);
                    NovaCompileProfile.increment("hir-to-mir.java.probe-success");
                    javaTypeCache.put(name, cls);
                    cacheResolvedJavaType(effectiveLoader, javaName, cls);
                    return cls;
                } catch (ClassNotFoundException ignored) {
                    NovaCompileProfile.increment("hir-to-mir.java.probe-miss");
                    int separator = candidate.lastIndexOf('.');
                    if (separator < prefix.length()) {
                        candidate = null;
                    } else {
                        candidate = candidate.substring(0, separator)
                                + '$' + candidate.substring(separator + 1);
                    }
                }
            }
        }
        NovaCompileProfile.increment("hir-to-mir.java.unresolved");
        NovaCompileProfile.increment("hir-to-mir.java.unresolved-name:" + javaName);
        javaTypeCache.put(name, null);
        if (cacheNegativeResolution) {
            putSharedJavaType(effectiveLoader, javaName, new SharedJavaTypeResolution(null));
            ClassLoader parentLoader = effectiveLoader.getParent();
            if (parentLoader != null) {
                putSharedJavaType(parentLoader, javaName, new SharedJavaTypeResolution(null));
            }
        }
        return null;
    }

    private static Class<?> tryLoadLocalJavaClass(String javaName, ClassLoader loader) {
        if (!(loader instanceof JavaClassLookup)) {
            return null;
        }
        JavaClassLookup lookup = (JavaClassLookup) loader;
        String candidate = javaName;
        while (candidate != null) {
            if (lookup.hasLocalClass(candidate)) {
                try {
                    return Class.forName(candidate, false, loader);
                } catch (ClassNotFoundException ignored) {
                    return null;
                }
            }
            int separator = candidate.lastIndexOf('.');
            if (separator < 0) {
                candidate = null;
            } else {
                candidate = candidate.substring(0, separator)
                        + '$' + candidate.substring(separator + 1);
            }
        }
        return null;
    }

    private static SharedJavaTypeResolution findSharedJavaType(ClassLoader effectiveLoader,
                                                                 String javaName,
                                                                 boolean allowNegativeResolution) {
        SharedJavaTypeResolution resolution = getSharedJavaType(effectiveLoader, javaName);
        if (resolution != null) {
            return resolution;
        }

        ClassLoader parentLoader = effectiveLoader.getParent();
        while (parentLoader != null) {
            resolution = getSharedJavaType(parentLoader, javaName);
            if (resolution != null) {
                Class<?> sharedClass = resolution.getJavaClass();
                if (sharedClass != null) {
                    return resolution;
                }
                if (allowNegativeResolution) {
                    Class<?> visibleClass = tryLoadJavaClass(javaName, effectiveLoader);
                    if (visibleClass != null) {
                        cacheResolvedJavaType(effectiveLoader, javaName, visibleClass);
                        return new SharedJavaTypeResolution(visibleClass);
                    }
                    // 父加载器的负结果不能直接作为子加载器的结果返回：子加载器
                    // 可能定义自己的同名类。但探测结果对当前子加载器仍然稳定，
                    // 需要落到子加载器键下，避免每个 lowering 再次穿透父级负缓存。
                    SharedJavaTypeResolution childNegative = new SharedJavaTypeResolution(null);
                    putSharedJavaType(effectiveLoader, javaName, childNegative);
                    return childNegative;
                }
            }
            parentLoader = parentLoader.getParent();
        }

        return null;
    }

    private static Class<?> tryLoadJavaClass(String javaName, ClassLoader loader) {
        String candidate = javaName;
        while (candidate != null) {
            try {
                return Class.forName(candidate, false, loader);
            } catch (ClassNotFoundException ignored) {
                int separator = candidate.lastIndexOf('.');
                if (separator < 0) {
                    candidate = null;
                } else {
                    candidate = candidate.substring(0, separator)
                            + '$' + candidate.substring(separator + 1);
                }
            }
        }
        return null;
    }

    private static void cacheResolvedJavaType(ClassLoader effectiveLoader, String javaName, Class<?> javaClass) {
        ClassLoader definingLoader = javaClass.getClassLoader();
        SharedJavaTypeResolution resolution = new SharedJavaTypeResolution(javaClass);
        if (definingLoader == null) {
            putSharedJavaType(effectiveLoader, javaName, resolution);
            ClassLoader parentLoader = effectiveLoader.getParent();
            if (parentLoader != null) {
                putSharedJavaType(parentLoader, javaName, resolution);
            }
            return;
        }
        putSharedJavaType(definingLoader, javaName, resolution);
        if (definingLoader != effectiveLoader) {
            putSharedJavaType(effectiveLoader, javaName, resolution);
        }
    }

    private static SharedJavaTypeResolution getSharedJavaType(ClassLoader loader, String javaName) {
        if (loader == null || javaName == null) {
            return null;
        }
        Map<String, SharedJavaTypeResolution> cache;
        synchronized (SHARED_JAVA_TYPE_CACHE) {
            cache = SHARED_JAVA_TYPE_CACHE.get(loader);
        }
        if (cache == null) {
            return null;
        }
        synchronized (cache) {
            SharedJavaTypeResolution resolution = cache.get(javaName);
            if (resolution == null) {
                return null;
            }
            if (!resolution.isNegative() && resolution.getJavaClass() == null) {
                cache.remove(javaName);
            }
            return resolution;
        }
    }

    private static void putSharedJavaType(ClassLoader loader, String javaName,
                                           SharedJavaTypeResolution resolution) {
        if (loader == null || javaName == null || resolution == null) {
            return;
        }
        Map<String, SharedJavaTypeResolution> cache;
        synchronized (SHARED_JAVA_TYPE_CACHE) {
            cache = SHARED_JAVA_TYPE_CACHE.get(loader);
            if (cache == null) {
                cache = new HashMap<String, SharedJavaTypeResolution>();
                SHARED_JAVA_TYPE_CACHE.put(loader, cache);
            }
        }
        synchronized (cache) {
            cache.put(javaName, resolution);
        }
    }

    /**
     * 注册外部模块（import）的类声明，预填充 classNames / novaMethodDescs 等，
     * 使主模块编译时能生成正确的方法描述符。
     */
    /**
     * 注册外部已知类型名（仅名称），使 typeToInternalName 能识别跨 evalRepl 的类引用。
     * 不加入 classNames 以避免影响方法分派逻辑。
     */
    public void registerExternalClassNames(Collection<String> names) {
        externalTypeNames.addAll(names);
    }

    public void registerExternalInterfaceNames(Collection<String> names) {
        interfaceNames.addAll(names);
    }

    public void registerExternalClasses(List<HirClass> externalClasses) {
        for (HirClass hc : externalClasses) {
            classNames.add(hc.getName());
            if (hc.getClassKind() == ClassKind.OBJECT) {
                objectNames.add(hc.getName());
            }
            if (hc.getClassKind() == ClassKind.INTERFACE) {
                interfaceNames.add(hc.getName());
            }
            Map<String, String> methodDescs = new HashMap<>();
            Map<String, List<String>> overloadDescs = new HashMap<>();
            Map<String, MirType> methodReturnTypes = new HashMap<>();
            Set<String> staticMethods = new HashSet<>();
            for (HirFunction m : hc.getMethods()) {
                if (!m.isExtensionFunction() && !m.getName().startsWith("<")) {
                    String descriptor = buildHirMethodDescriptor(m);
                    methodDescs.put(m.getName(), descriptor);
                    if (m.getModifiers().contains(Modifier.STATIC)) {
                        staticMethods.add(m.getName());
                    }
                    List<String> overloads = overloadDescs.get(m.getName());
                    if (overloads == null) {
                        overloads = new ArrayList<>();
                        overloadDescs.put(m.getName(), overloads);
                    }
                    overloads.add(buildHirOverloadDescriptor(m));
                    if (m.getReturnType() != null) {
                        methodReturnTypes.put(m.getName(), hirTypeToMir(m.getReturnType()));
                    }
                }
            }
            if (!methodDescs.isEmpty()) {
                novaMethodDescs.put(hc.getName(), methodDescs);
                novaMethodOverloadDescs.put(hc.getName(), overloadDescs);
            }
            if (!staticMethods.isEmpty()) {
                novaStaticMethodNames.put(hc.getName(), staticMethods);
            }
            if (!methodReturnTypes.isEmpty()) {
                novaMethodReturnTypes.put(hc.getName(), methodReturnTypes);
            }
            // 记录字段名（用于 lowerVarRef 区分 this.field 和全局变量）
            // 始终注册（即使为空），使字段保护逻辑能正确区分字段和外部变量
            Set<String> fieldSet = new HashSet<>();
            for (HirField f : hc.getFields()) {
                fieldSet.add(f.getName());
            }
            classFieldNames.put(hc.getName(), fieldSet);
            // 记录继承关系（也检查 externalTypeNames 以支持跨 evalRepl 的继承）
            if (hc.getSuperClass() != null) {
                String superName = typeToInternalName(hc.getSuperClass());
                if (classNames.contains(superName) || externalTypeNames.contains(superName)) {
                    classSuperClass.put(hc.getName(), superName);
                }
                if (!isKnownNovaType(superName) && resolveJavaClass(superName) != null) {
                    javaSuperClassNames.put(hc.getName(), superName);
                }
            }
            List<String> ifaces = new ArrayList<>();
            if (hc.getSuperClass() != null) {
                String superName = typeToInternalName(hc.getSuperClass());
                Class<?> javaSuperType = isKnownNovaType(superName) ? null : resolveJavaClass(superName);
                if (interfaceNames.contains(superName)
                        || (javaSuperType != null && javaSuperType.isInterface())) {
                    ifaces.add(superName);
                }
            }
            for (HirType interfaceType : hc.getInterfaces()) {
                ifaces.add(typeToInternalName(interfaceType));
            }
            if (!ifaces.isEmpty()) {
                classInterfaceMap.put(hc.getName(), ifaces);
            }
        }
    }

    public MirModule lower(HirModule hirModule) {
        // 计算模块类名
        String packagePrefix = hirModule.getPackageName() != null && !hirModule.getPackageName().isEmpty()
                ? hirModule.getPackageName().replace('.', '/') + "/" : "";
        currentPackagePrefix = packagePrefix;
        moduleClassName = packagePrefix + "$Module";

        long profileStart = NovaCompileProfile.start();
        // 收集 Java import 映射 + Nova import 类名
        // 收集用于运行时注册的 import 元数据
        Map<String, String> javaImportsMeta = new HashMap<>();
        Map<String, String> staticImportsMeta = new HashMap<>();
        List<String> staticWildcardImportsMeta = new ArrayList<>();
        List<String> wildcardImportsMeta = new ArrayList<>();
        List<MirModule.NovaImportInfo> novaImportInfos = new ArrayList<>();
        for (HirImport imp : hirModule.getImports()) {
            if (imp.isStringModule()) {
                novaImportInfos.add(new MirModule.NovaImportInfo(
                        imp.getQualifiedName(), null, true, true));
            } else if (imp.isJava()) {
                String qn = imp.getQualifiedName();
                if (imp.isWildcard()) {
                    wildcardImportsMeta.add(qn);
                } else {
                    String simpleName = imp.hasAlias() ? imp.getAlias()
                            : qn.substring(qn.lastIndexOf('.') + 1);
                    JavaTypeDescriptor importedType = JavaTypeOracle.get().resolve(qn);
                    String internalName = importedType != null
                            ? importedType.getQualifiedName().replace('.', '/')
                            : qn.replace('.', '/');
                    javaImports.put(simpleName, internalName);
                    javaImportsMeta.put(simpleName, qn);
                }
            } else if (imp.isStatic()) {
                String qn = imp.getQualifiedName();
                if (imp.isWildcard()) {
                    staticWildcardImportsMeta.add(qn);
                    Class<?> importedClass = resolveJavaClass(qn);
                    if (importedClass == null) {
                        throw new IllegalArgumentException(
                                "Cannot resolve Java static import owner: " + qn);
                    }
                    String internalName = importedClass.getName().replace('.', '/');
                    staticWildcardImports.add(internalName);
                } else {
                    String simpleName = imp.hasAlias() ? imp.getAlias()
                            : qn.substring(qn.lastIndexOf('.') + 1);
                    staticImportsMeta.put(simpleName, qn);
                    int memberSeparator = qn.lastIndexOf('.');
                    String ownerName = qn.substring(0, memberSeparator);
                    String memberName = qn.substring(memberSeparator + 1);
                    Class<?> importedClass = resolveJavaClass(ownerName);
                    if (importedClass == null) {
                        throw new IllegalArgumentException(
                                "Cannot resolve Java static import owner: " + ownerName);
                    }
                    String internalName = importedClass.getName().replace('.', '/');
                    staticImports.put(simpleName, internalName + "." + memberName);
                }
            } else {
                String qn = imp.getQualifiedName();

                // 自动识别 Java 包导入（Parser 未标记 isJava 时的回退）
                if (qn.startsWith("java.") || qn.startsWith("javax.") || qn.startsWith("org.") || qn.startsWith("com.")) {
                    try {
                        ClassLoader loader = Thread.currentThread().getContextClassLoader();
                        if (loader == null) {
                            loader = HirToMirLowering.class.getClassLoader();
                        }
                        Class.forName(qn, false, loader);
                        // 确认是 Java 类，按 Java import 处理
                        String simpleName = imp.hasAlias() ? imp.getAlias()
                                : qn.substring(qn.lastIndexOf('.') + 1);
                        String internalName = qn.replace('.', '/');
                        javaImports.put(simpleName, internalName);
                        javaImportsMeta.put(simpleName, qn);
                        continue;
                    } catch (ClassNotFoundException ignored) {
                        // 不是 Java 类，走 Nova 模块处理
                    }
                }

                // 检查是否为内置模块（nova.time, nova.io 等）
                String builtinModule = BuiltinModuleExports.resolveModuleName(qn);
                if (builtinModule != null && BuiltinModuleExports.has(builtinModule)) {
                    // 编译模式：将命名空间注册为 javaImports，将函数通过反射自动发现
                    String symbol = imp.isWildcard() ? null
                            : (imp.hasAlias() ? imp.getAlias() : qn.substring(qn.lastIndexOf('.') + 1));
                    if (imp.isWildcard()) {
                        javaImports.putAll(BuiltinModuleExports.getNamespaces(builtinModule));
                    } else {
                        Map<String, String> ns = BuiltinModuleExports.getNamespaces(builtinModule);
                        if (ns.containsKey(symbol)) {
                            javaImports.put(symbol, ns.get(symbol));
                        }
                    }
                    // 反射发现模块顶层函数
                    String moduleClass = BuiltinModuleExports.getModuleClass(builtinModule);
                    if (moduleClass != null) {
                        discoverModuleFunctions(moduleClass, symbol);
                    }
                } else if (!imp.isWildcard() && externalTypeNames.isEmpty()) {
                    // 非 evalRepl 场景：首字母大写的符号假定为类名
                    // evalRepl 场景完全跳过（运行时 NovaScriptContext/Environment 动态解析）
                    String symbolName = imp.hasAlias() ? imp.getAlias()
                            : qn.substring(qn.lastIndexOf('.') + 1);
                    if (symbolName.length() > 0 && Character.isUpperCase(symbolName.charAt(0))) {
                        classNames.add(symbolName);
                    }
                }
                novaImportInfos.add(new MirModule.NovaImportInfo(
                        qn, imp.hasAlias() ? imp.getAlias() : null, imp.isWildcard()));
            }
        }

        NovaCompileProfile.add("hir-to-mir.imports", profileStart);

        profileStart = NovaCompileProfile.start();
        // 提升嵌套类定义到顶层（支持函数/方法体内的类声明）
        hoistNestedClasses(hirModule.getDeclarations());

        // 类型必须先于描述符、继承关系和方法体完成预声明，确保前向引用不会被
        // typeToInternalName 误判为 Java 类型并触发失败的 Class.forName 探测。
        predeclareNovaTypes(hirModule);
        NovaCompileProfile.add("hir-to-mir.predeclare", profileStart);

        profileStart = NovaCompileProfile.start();
        // 第一遍：收集顶层函数名、类名、方法描述符、类型别名
        // 预扫描 main() 体内的顶层字段（scriptMode 下 var/val 声明被合成到 main 中）
        if (scriptMode) {
            for (HirDecl decl : hirModule.getDeclarations()) {
                if (decl instanceof HirFunction && "main".equals(decl.getName())) {
                    HirFunction mainFn = (HirFunction) decl;
                    if (mainFn.getBody() instanceof Block) {
                        for (Statement stmt : ((Block) mainFn.getBody()).getStatements()) {
                            if (stmt instanceof HirDeclStmt && ((HirDeclStmt) stmt).getDeclaration() instanceof HirField) {
                                HirField hf = (HirField) ((HirDeclStmt) stmt).getDeclaration();
                                topLevelFieldNames.put(hf.getName(), hf.isVal());
                                if (hf.getType() != null) {
                                    topLevelFieldTypes.put(hf.getName(), hf.getType());
                                }
                                // javaClass() 常量传播预扫描
                                if (hf.isVal() && hf.hasInitializer()) {
                                    String jcName = extractJavaClassName(hf.getInitializer());
                                    if (jcName != null) {
                                        javaClassBindings.put(hf.getName(), jcName.replace('.', '/'));
                                    }
                                }
                            }
                        }
                    }
                    break;
                }
            }
        }
        for (HirDecl decl : hirModule.getDeclarations()) {
            if (decl instanceof HirTypeAlias) {
                typeAliasMap.put(((HirTypeAlias) decl).getName(), ((HirTypeAlias) decl).getTargetType());
                continue;
            }
            if (decl instanceof HirFunction && !"main".equals(decl.getName())) {
                HirFunction hf = (HirFunction) decl;
                if (!hf.isExtensionFunction()) {
                    topLevelFunctionNames.add(decl.getName());
                    topLevelFuncDescs.put(decl.getName(), buildHirMethodDescriptor(hf));
                    topLevelFunctionDecls.put(decl.getName(), hf);
                }
            } else if (decl instanceof HirClass) {
                HirClass hc = (HirClass) decl;
                String className = localClassInternalName(hc.getName());
                // 记录类实现的接口
                {
                    List<String> ifaces = new ArrayList<>();
                    if (hc.getSuperClass() != null) {
                        String sn = typeToInternalName(hc.getSuperClass());
                        Class<?> javaSuperType = isKnownNovaType(sn) ? null : resolveJavaClass(sn);
                        if (interfaceNames.contains(sn)
                                || (javaSuperType != null && javaSuperType.isInterface())) {
                            ifaces.add(sn);
                        }
                    }
                    for (HirType it : hc.getInterfaces()) {
                        ifaces.add(typeToInternalName(it));
                    }
                    if (!ifaces.isEmpty()) classInterfaceMap.put(className, ifaces);
                }
                // 预收集方法描述符（调用端查找用）
                Map<String, String> methodDescs = new HashMap<>();
                Map<String, List<String>> overloadDescs = new HashMap<>();
                Map<String, MirType> methodReturnTypes = new HashMap<>();
                Set<String> staticMethods = new HashSet<>();
                for (HirFunction m : hc.getMethods()) {
                    if (!m.isExtensionFunction() && !m.getName().startsWith("<")) {
                        String descriptor = buildHirMethodDescriptor(m);
                        methodDescs.put(m.getName(), descriptor);
                        if (m.getModifiers().contains(Modifier.STATIC)) {
                            staticMethods.add(m.getName());
                        }
                        List<String> overloads = overloadDescs.get(m.getName());
                        if (overloads == null) {
                            overloads = new ArrayList<>();
                            overloadDescs.put(m.getName(), overloads);
                        }
                        overloads.add(buildHirOverloadDescriptor(m));
                        if (m.getReturnType() != null) {
                            methodReturnTypes.put(m.getName(), hirTypeToMir(m.getReturnType()));
                        }
                    }
                }
                // 枚举类: 注册内置 name()/ordinal() 方法描述符
                if (hc.getClassKind() == ClassKind.ENUM) {
                    methodDescs.put("name", "()Ljava/lang/Object;");
                    methodDescs.put("ordinal", "()Ljava/lang/Object;");
                }
                novaMethodDescs.put(className, methodDescs);
                novaMethodOverloadDescs.put(className, overloadDescs);
                if (!staticMethods.isEmpty()) {
                    novaStaticMethodNames.put(className, staticMethods);
                }
                if (!methodReturnTypes.isEmpty()) {
                    novaMethodReturnTypes.put(className, methodReturnTypes);
                }
                // 记录主构造器与全部构造器声明（用于默认参数与命名参数填充）
                if (!hc.getConstructors().isEmpty()) {
                    classConstructorDecls.put(className, hc.getConstructors().get(0));
                    classAllConstructorDecls.put(className, hc.getConstructors());
                }
                // 记录字段名（用于区分字段调用和方法调用）
                // 始终注册（即使为空），使字段保护逻辑能正确区分字段和外部变量
                Set<String> fieldSet = new HashSet<>();
                for (HirField f : hc.getFields()) {
                    fieldSet.add(f.getName());
                }
                classFieldNames.put(className, fieldSet);
                // 记录注解数据（用于 .annotations 访问）
                if (hc.getAnnotations() != null && !hc.getAnnotations().isEmpty()) {
                    classAnnotationData.put(className, hc.getAnnotations());
                }
                // 记录继承关系（也检查 externalTypeNames 以支持跨 evalRepl 的继承）
                if (hc.getSuperClass() != null) {
                    String superName = typeToInternalName(hc.getSuperClass());
                    if (classNames.contains(superName) || externalTypeNames.contains(superName)) {
                        classSuperClass.put(className, superName);
                    }
                    if (!isKnownNovaType(superName) && resolveJavaClass(superName) != null) {
                        javaSuperClassNames.put(className, superName);
                    }
                }
            }
        }

        // 修复 override 方法描述符：继承父类方法的描述符
        for (HirDecl decl : hirModule.getDeclarations()) {
            if (decl instanceof HirClass) {
                HirClass hc = (HirClass) decl;
                String className = localClassInternalName(hc.getName());
                Map<String, String> childDescs = novaMethodDescs.get(className);
                if (childDescs == null) {
                    continue;
                }
                // 已按父类修正的方法名：其余父类型只处理未命中的方法，避免覆盖父类签名
                Set<String> resolvedNames = new HashSet<>();
                String superName = classSuperClass.get(className);
                if (superName != null) {
                    for (HirFunction m : hc.getMethods()) {
                        if (m.getModifiers().contains(Modifier.OVERRIDE)) {
                            String parentDesc = lookupNovaMethodDescInherited(superName, m.getName());
                            if (parentDesc != null) {
                                childDescs.put(m.getName(), parentDesc);
                                resolvedNames.add(m.getName());
                            }
                        }
                    }
                }
                // Java 超类方法覆盖：通过反射获取 Java 方法的正确描述符
                if (superName == null && hc.getSuperClass() != null) {
                    String javaSuperName = typeToInternalName(hc.getSuperClass());
                    Class<?> javaSuperClass = resolveJavaClass(javaSuperName);
                    if (javaSuperClass != null) {
                        for (HirFunction m : hc.getMethods()) {
                            java.lang.reflect.Method javaMethod =
                                    findJavaMethod(javaSuperClass, m.getName(), m.getParams().size());
                            if (javaMethod != null) {
                                childDescs.put(m.getName(), buildJavaMethodDesc(javaMethod));
                                resolvedNames.add(m.getName());
                            }
                        }
                    }
                }
                // 其余父类型（接口）：上面的两条分支只覆盖首个父类型，接口成员需要单独修正
                correctInterfaceOverrideDescriptors(hc, childDescs, resolvedNames);
            }
        }

        // 默认参数桥接入口必须在任何方法体降级之前登记：降级某个调用点时若只看到全参数入口，
        // 就会为省略默认实参的调用压入不足的实参，产出无法通过 JVM 校验的字节码。
        registerDefaultArgumentBridgeDescs(hirModule);

        NovaCompileProfile.add("hir-to-mir.prepass", profileStart);

        List<MirClass> classes = new ArrayList<>();
        List<MirFunction> topLevel = new ArrayList<>();

        profileStart = NovaCompileProfile.start();
        for (HirDecl declaration : hirModule.getDeclarations()) {
            if (declaration instanceof HirField) {
                HirField field = (HirField) declaration;
                if (field.isExtensionProperty()) {
                    scriptExtensionProperties.put(typeToInternalName(field.getReceiverType()) + ":" + field.getName(), field);
                }
            }
        }

        for (HirDecl decl : hirModule.getDeclarations()) {
            if (decl instanceof HirClass) {
                currentEnclosingClassName = localClassInternalName(decl.getName());
                long classStart = NovaCompileProfile.start();
                classes.add(lowerClass((HirClass) decl));
                NovaCompileProfile.add("hir-to-mir.class", classStart);
            } else if (decl instanceof HirFunction) {
                currentEnclosingClassName = moduleClassName;
                HirFunction hf = (HirFunction) decl;
                if (hf.isExtensionFunction()) {
                    // 顶层扩展函数 → 静态方法 + 注册到扩展函数表
                    long functionStart = NovaCompileProfile.start();
                    MirFunction extFunc = lowerExtensionFunction(hf, moduleClassName);
                    NovaCompileProfile.add("hir-to-mir.function", functionStart);
                    topLevel.add(extFunc);
                    extensionMethods.put(hf.getName(), moduleClassName);
                    extensionDescriptors.put(hf.getName(), extFunc.getOverrideDescriptor());
                    // 记录扩展函数元数据（MirInterpreter 注册用）
                    String receiverTypeName = hf.getReceiverType() != null
                            ? typeToInternalName(hf.getReceiverType()) : "java/lang/Object";
                    extensionFunctionInfos.add(new MirModule.ExtensionFunctionInfo(
                            receiverTypeName, hf.getName()));
                } else {
                    long functionStart = NovaCompileProfile.start();
                    MirFunction func = lowerFunction(hf, null);
                    NovaCompileProfile.add("hir-to-mir.function", functionStart);
                    String tlDesc = topLevelFuncDescs.get(decl.getName());
                    if (tlDesc != null) {
                        func.setOverrideDescriptor(tlDesc);
                    }
                    topLevel.add(func);
                }
            } else if (decl instanceof HirField) {
                currentEnclosingClassName = moduleClassName;
                HirField hf = (HirField) decl;
                if (hf.isExtensionProperty() && (hf.getInitializer() != null || hf.hasCustomGetter())) {
                    // 扩展属性 → 生成 getter 函数并记录元数据
                    String receiverTypeName = typeToInternalName(hf.getReceiverType());
                    String getterName = "__extprop__" + receiverTypeName.replace("/", "_").replace("$", "_")
                            + "__" + hf.getName();
                    MirFunction getter = lowerExtensionPropertyGetter(hf, receiverTypeName, getterName);
                    topLevel.add(getter);
                    extensionPropertyInfos.add(new MirModule.ExtensionPropertyInfo(
                            receiverTypeName, hf.getName(), getterName));
                }
            }
        }

        NovaCompileProfile.add("hir-to-mir.lower-decls", profileStart);

        profileStart = NovaCompileProfile.start();
        // 添加匿名类
        classes.addAll(additionalClasses);

        // 编译完成，清理反射缓存
        javaMethodCache.clear();
        javaTypeCache.clear();

        MirModule module = new MirModule(hirModule.getPackageName(), classes, topLevel);
        // 顶层变量 → $Module 静态字段
        if (!topLevelFieldNames.isEmpty()) {
            List<MirField> tlFields = new ArrayList<>();
            for (Map.Entry<String, Boolean> e : topLevelFieldNames.entrySet()) {
                Set<Modifier> mods = new HashSet<>();
                mods.add(Modifier.STATIC);
                mods.add(Modifier.PUBLIC);
                if (Boolean.TRUE.equals(e.getValue())) mods.add(Modifier.FINAL);
                HirType declaredHirType = topLevelFieldTypes.get(e.getKey());
                MirType fieldType = declaredHirType != null
                        ? hirTypeToMir(declaredHirType) : MirType.ofDynamic(false);
                tlFields.add(new MirField(e.getKey(), fieldType, mods));
            }
            module.setTopLevelFields(tlFields);
        }
        if (!extensionPropertyInfos.isEmpty()) {
            module.setExtensionProperties(extensionPropertyInfos);
        }
        if (!extensionFunctionInfos.isEmpty()) {
            module.setExtensionFunctions(extensionFunctionInfos);
        }
        if (!javaImportsMeta.isEmpty()) {
            module.setJavaImports(javaImportsMeta);
        }
        if (!staticImportsMeta.isEmpty()) {
            module.setStaticImports(staticImportsMeta);
        }
        if (!staticWildcardImportsMeta.isEmpty()) {
            module.setStaticWildcardImports(staticWildcardImportsMeta);
        }
        if (!wildcardImportsMeta.isEmpty()) {
            module.setWildcardJavaImports(wildcardImportsMeta);
        }
        if (!novaImportInfos.isEmpty()) {
            module.setNovaImports(novaImportInfos);
        }

        // 文件注解透传
        if (!hirModule.getFileAnnotations().isEmpty()) {
            List<MirModule.FileAnnotationInfo> fileAnns = new ArrayList<>();
            for (HirAnnotation ann : hirModule.getFileAnnotations()) {
                Map<String, Object> evalArgs = new LinkedHashMap<>();
                for (Map.Entry<String, Expression> e : ann.getArgs().entrySet()) {
                    evalArgs.put(e.getKey(), evalConstantExpr(e.getValue()));
                }
                fileAnns.add(new MirModule.FileAnnotationInfo(ann.getName(), evalArgs));
            }
            module.setFileAnnotations(fileAnns);
        }
        NovaCompileProfile.add("hir-to-mir.assemble", profileStart);

        return module;
    }

    /**
     * 提升嵌套类定义到顶层声明列表。
     * 支持在函数/方法体内定义的类（如 object Test { fun run() { class Foo ... } }）。
     */
    private void hoistNestedClasses(List<HirDecl> declarations) {
        List<HirClass> hoisted = new ArrayList<>();
        for (HirDecl decl : declarations) {
            if (decl instanceof HirClass) {
                for (HirFunction m : ((HirClass) decl).getMethods()) {
                    collectNestedClasses(m.getBody(), hoisted);
                }
            } else if (decl instanceof HirFunction) {
                collectNestedClasses(((HirFunction) decl).getBody(), hoisted);
            }
        }
        declarations.addAll(hoisted);
    }

    private void collectNestedClasses(AstNode node, List<HirClass> result) {
        if (node == null) return;
        if (node instanceof Block) {
            for (Statement stmt : ((Block) node).getStatements()) {
                collectNestedClasses(stmt, result);
            }
        } else if (node instanceof HirDeclStmt) {
            HirDecl decl = ((HirDeclStmt) node).getDeclaration();
            if (decl instanceof HirClass) {
                result.add((HirClass) decl);
                // 递归提升嵌套类内部的类定义
                for (HirFunction m : ((HirClass) decl).getMethods()) {
                    collectNestedClasses(m.getBody(), result);
                }
            } else if (decl instanceof HirFunction) {
                collectNestedClasses(((HirFunction) decl).getBody(), result);
            }
        } else if (node instanceof IfStmt) {
            collectNestedClasses(((IfStmt) node).getThenBranch(), result);
            collectNestedClasses(((IfStmt) node).getElseBranch(), result);
        }
    }

    private MirClass lowerClass(HirClass hirClass) {
        List<MirField> fields = new ArrayList<>();
        for (HirField f : hirClass.getFields()) {
            MirField mf = new MirField(f.getName(), hirTypeToMir(f.getType()), f.getModifiers());
            if (f.hasCustomGetter()) mf.setGetterFunctionName("get$" + f.getName());
            if (f.hasCustomSetter()) mf.setSetterFunctionName("set$" + f.getName());
            if (f.getAnnotations() != null && !f.getAnnotations().isEmpty()) {
                mf.setHirAnnotations(f.getAnnotations());
            }
            fields.add(mf);
        }

        String className = localClassInternalName(hirClass.getName());

        // 枚举条目 → 静态字段（使用 Object 描述符以匹配 GETSTATIC/PUTSTATIC）
        List<HirEnumEntry> enumEntries = hirClass.getEnumEntries();
        if (hirClass.getClassKind() == ClassKind.ENUM && enumEntries != null) {
            for (HirEnumEntry entry : enumEntries) {
                Set<Modifier> mods = EnumSet.of(Modifier.PUBLIC, Modifier.STATIC, Modifier.FINAL);
                fields.add(new MirField(entry.getName(),
                        MirType.ofObject("java/lang/Object"), mods));
            }
            // 枚举内置隐藏字段: $name (String), $ordinal (Integer)
            fields.add(new MirField("$name", MirType.ofObject("java/lang/Object"),
                    EnumSet.noneOf(Modifier.class)));
            fields.add(new MirField("$ordinal", MirType.ofObject("java/lang/Object"),
                    EnumSet.noneOf(Modifier.class)));
        }

        // 提前注册自定义 getter/setter（方法体 lowering 时需要查询）
        for (HirField f : hirClass.getFields()) {
            if (f.hasCustomGetter()) {
                customGetters.add(className + ":" + f.getName());
            }
            if (f.hasCustomSetter()) {
                customSetters.add(className + ":" + f.getName());
            }
        }

        List<MirFunction> methods = new ArrayList<>();
        for (HirFunction m : hirClass.getMethods()) {
            if (m.isExtensionFunction()) {
                MirFunction extFunc = lowerExtensionFunction(m, className);
                methods.add(extFunc);
                extensionMethods.put(m.getName(), className);
                extensionDescriptors.put(m.getName(), extFunc.getOverrideDescriptor());
            } else {
                boolean isStatic = m.getModifiers().contains(Modifier.STATIC);
                long functionStart = NovaCompileProfile.start();
                MirFunction func = lowerFunction(m, isStatic ? null : className);
                NovaCompileProfile.add("hir-to-mir.function", functionStart);
                // 设置类型化描述符（跳过构造器和类初始化器）
                if (!m.getName().startsWith("<")) {
                    Map<String, String> classDescs = novaMethodDescs.get(className);
                    if (classDescs != null && classDescs.containsKey(m.getName())) {
                        String overrideDescriptor = classDescs.get(m.getName());
                        if (descriptorParameterCount(overrideDescriptor) == m.getParams().size()) {
                            func.setOverrideDescriptor(overrideDescriptor);
                        }
                    }
                }
                methods.add(func);
                if (!m.getName().startsWith("<") && m.getBody() != null) {
                    addDefaultArgumentBridges(hirClass, m, func, className, methods);
                }
            }
        }
        // 两遍构造器处理：第一遍正常 lower，第二遍尝试内联次级构造器委托链
        Map<HirFunction, MirFunction> ctorMap = new LinkedHashMap<>();
        Set<Integer> existingCtorArities = new HashSet<>();
        for (HirFunction c : hirClass.getConstructors()) {
            existingCtorArities.add(c.getParams().size());
            ctorMap.put(c, lowerConstructor(c, className, hirClass.getFields(),
                    hirClass.getSuperConstructorArgs(), hirClass.getInstanceInitializers()));
        }
        for (Map.Entry<HirFunction, MirFunction> entry : ctorMap.entrySet()) {
            if (entry.getKey().hasDelegation()) {
                tryInlineConstructorDelegation(entry.getKey(), entry.getValue(),
                        hirClass.getConstructors(), hirClass.getFields(),
                        hirClass.getInstanceInitializers());
            }
            methods.add(entry.getValue());
        }
        // 为带默认参数的构造器生成默认参数桥接构造器，支持子类省略父类默认参数及跨模块调用
        for (HirFunction c : hirClass.getConstructors()) {
            addDefaultConstructorBridges(hirClass, c, className, existingCtorArities, methods);
        }

        // 无显式构造器时，生成合成构造器以初始化字段默认值或绑定超类构造调用
        if (hirClass.getConstructors().isEmpty() && hirClass.getClassKind() != ClassKind.INTERFACE) {
            MirFunction syntheticCtor = generateFieldInitConstructor(hirClass, className);
            List<Expression> superCtorExprs = hirClass.getSuperConstructorArgs();
            String superName = classSuperClass.get(className);
            boolean hasSuperArgs = superCtorExprs != null && !superCtorExprs.isEmpty();
            if (hasSuperArgs || superName != null) {
                if (syntheticCtor == null) {
                    syntheticCtor = new MirFunction("<init>", MirType.ofVoid(),
                            Collections.emptyList(), EnumSet.of(Modifier.PUBLIC));
                    MirBuilder b = new MirBuilder(syntheticCtor);
                    b.newLocal("this", MirType.ofObject(className));
                    b.emitReturnVoid(hirClass.getLocation());
                }
                attachSuperConstructorCall(syntheticCtor, className, superCtorExprs, hirClass.getLocation());
            }
            if (syntheticCtor != null) {
                methods.add(syntheticCtor);
            }
        }

        // 自定义属性访问器 → 合成 getter/setter 方法
        for (HirField f : hirClass.getFields()) {
            if (f.hasCustomGetter()) {
                methods.add(generatePropertyGetter(f, className));
                customGetters.add(className + ":" + f.getName());
            }
            if (f.hasCustomSetter()) {
                methods.add(generatePropertySetter(f, className));
                customSetters.add(className + ":" + f.getName());
            }
        }

        // 枚举: 生成 name()/ordinal() 方法 + <clinit> 初始化枚举条目
        if (hirClass.getClassKind() == ClassKind.ENUM && enumEntries != null
                && !enumEntries.isEmpty()) {
            methods.add(generateEnumNameMethod(className));
            methods.add(generateEnumOrdinalMethod(className));
            methods.add(generateEnumClinit(hirClass, className));
        }

        // 静态字段初始化: 生成 <clinit>（如 companion object 字段）
        if (hirClass.getClassKind() != ClassKind.ENUM) {
            MirFunction staticClinit = generateStaticFieldClinit(hirClass, className);
            if (staticClinit != null) {
                methods.add(staticClinit);
            }
        }

        String superClass = "java/lang/Object";
        List<String> interfaces = new ArrayList<>();

        if (hirClass.getSuperClass() != null) {
            String resolved = typeToInternalName(hirClass.getSuperClass());
            if (interfaceNames.contains(resolved)) {
                // Nova 定义的接口
                interfaces.add(resolved);
            } else if (isKnownNovaType(resolved)) {
                // Nova 类型已在本编译单元预声明，不能在字节码输出前反向探测 ClassLoader。
                superClass = resolved;
            } else {
                Class<?> javaClass = resolveJavaClass(resolved);
                if (javaClass != null && javaClass.isInterface()) {
                    interfaces.add(resolved);
                } else {
                    superClass = resolved;
                }
            }
        }
        for (HirType iface : hirClass.getInterfaces()) {
            interfaces.add(typeToInternalName(iface));
        }

        // 收集注解名
        List<String> annotationNames = new ArrayList<>();
        if (hirClass.getAnnotations() != null) {
            for (HirAnnotation ann : hirClass.getAnnotations()) {
                annotationNames.add(ann.getName());
            }
        }

        MirClass mirClass = new MirClass(hirClass.getName(), hirClass.getClassKind(),
                hirClass.getModifiers(), superClass, interfaces, fields, methods,
                annotationNames);
        if (hirClass.getAnnotations() != null && !hirClass.getAnnotations().isEmpty()) {
            mirClass.setHirAnnotations(hirClass.getAnnotations());
        }
        // annotation class 参数默认值提取
        if (hirClass.getClassKind() == ClassKind.ANNOTATION) {
            Map<String, Expression> defaults = new LinkedHashMap<>();
            for (HirField f : hirClass.getFields()) {
                if (f.getInitializer() != null) {
                    defaults.put(f.getName(), f.getInitializer());
                }
            }
            if (!defaults.isEmpty()) {
                mirClass.setAnnotationDefaults(defaults);
            }
        }
        return mirClass;
    }

    private int descriptorParameterCount(String descriptor) {
        if (descriptor == null || descriptor.isEmpty()) {
            return -1;
        }
        int start = descriptor.indexOf('(');
        int end = descriptor.indexOf(')');
        if (start < 0 || end <= start) {
            return -1;
        }
        return org.objectweb.asm.Type.getArgumentTypes(descriptor).length;
    }

    private MirFunction generateEnumClinit(HirClass hirClass, String className) {
        Set<Modifier> staticMods = EnumSet.of(Modifier.STATIC);
        MirFunction clinit = new MirFunction("<clinit>", MirType.ofVoid(),
                Collections.emptyList(), staticMods);
        MirBuilder builder = new MirBuilder(clinit);
        SourceLocation loc = hirClass.getLocation();

        int ordinal = 0;
        for (HirEnumEntry entry : hirClass.getEnumEntries()) {
            int[] args = lowerArgs(entry.getArgs(), builder);
            int instance = builder.emitNewObject(className, args, loc);
            // 设置枚举条目的 $name 和 $ordinal 隐藏字段
            int nameConst = builder.emitConstString(entry.getName(), loc);
            builder.emitSetField(instance, "$name", nameConst, loc);
            int ordinalConst = builder.emitConstInt(ordinal, loc);
            builder.emitSetField(instance, "$ordinal", ordinalConst, loc);
            builder.emitSetStatic(className, entry.getName(),
                    MethodDescriptor.OBJECT_DESC, instance, loc);
            ordinal++;
        }
        builder.emitReturnVoid(loc);
        return clinit;
    }

    /**
     * 按接口声明修正 override 方法的入口描述符。
     * <p>类声明多个父类型时，HIR 只把首个父类型登记为 superClass，其余父类型只记录在 interfaces 中。
     * 若这些接口声明的方法在 Nova 侧省略了返回类型，MIR 会以 Object 作为返回类型，
     * 生成的入口无法满足接口签名，JVM 通过接口调用时会抛 {@code AbstractMethodError}。</p>
     * <p>多个接口对同一入口给出不同签名、或接口要求 void 而实现声明了返回值时，无法用同一个
     * JVM 方法同时满足，此时把冲突记录到 {@link #overrideConflicts}，由编译管线报错而不是任选其一。</p>
     *
     * @param hirClass 待修正的 HIR 类
     * @param childDescs 该类已登记的方法描述符，修正结果写回此表
     * @param resolvedNames 已按父类修正过的方法名，跳过以免覆盖父类签名
     */
    private void correctInterfaceOverrideDescriptors(HirClass hirClass, Map<String, String> childDescs,
                                                     Set<String> resolvedNames) {
        List<String> candidates = collectInterfaceCandidates(hirClass);
        if (candidates.isEmpty()) {
            return;
        }
        for (HirFunction method : hirClass.getMethods()) {
            if (resolvedNames.contains(method.getName()) || !needsSuperTypeDescriptor(method)) {
                continue;
            }
            String ownDescriptor = buildHirMethodDescriptor(method);
            List<String> matchedTypes = new ArrayList<>();
            List<String> matchedDescriptors = new ArrayList<>();
            for (String candidate : candidates) {
                String descriptor = resolveSuperTypeMemberDesc(candidate, method);
                // 只接受参数列表与实现一致的候选；参数不同的同名成员属于另一个重载，不是本方法的父声明
                if (descriptor == null
                        || !hasSameParameterList(Collections.singletonList(ownDescriptor), descriptor)) {
                    continue;
                }
                matchedTypes.add(candidate);
                matchedDescriptors.add(descriptor);
            }
            if (matchedDescriptors.isEmpty()) {
                continue;
            }
            if (new HashSet<>(matchedDescriptors).size() > 1) {
                overrideConflicts.add(describeDescriptorConflict(hirClass, method, matchedTypes, matchedDescriptors));
                continue;
            }
            String descriptor = matchedDescriptors.get(0);
            if (!canAdoptSuperTypeDescriptor(method, descriptor)) {
                overrideConflicts.add(describeReturnTypeConflict(
                        hirClass, method, matchedTypes.get(0), descriptor, ownDescriptor));
                continue;
            }
            childDescs.put(method.getName(), descriptor);
            resolvedNames.add(method.getName());
        }
    }

    /**
     * 收集参与接口覆写修正的父类型：声明的全部接口，以及"首个父类型为接口"的那一个。
     *
     * @param hirClass 待处理的 HIR 类
     * @return 按声明顺序排列的父类型 JVM 内部名
     */
    private List<String> collectInterfaceCandidates(HirClass hirClass) {
        List<String> candidates = new ArrayList<>();
        for (HirType interfaceType : hirClass.getInterfaces()) {
            String interfaceName = typeToInternalName(interfaceType);
            if (interfaceName != null) {
                candidates.add(interfaceName);
            }
        }
        // HIR 不区分首个父类型是类还是接口，首个父类型为接口时同样需要修正
        HirType firstType = hirClass.getSuperClass();
        if (firstType != null) {
            String firstName = typeToInternalName(firstType);
            if (firstName != null && isInterfaceType(firstName)) {
                candidates.add(firstName);
            }
        }
        return candidates;
    }

    /**
     * 生成"多个父类型对同一入口给出不同签名"的诊断文本。
     *
     * @param hirClass 实现类
     * @param method 冲突的方法声明
     * @param types 命中的父类型 JVM 内部名
     * @param descriptors 与之一一对应的入口描述符
     * @return 面向脚本作者的诊断文本
     */
    private String describeDescriptorConflict(HirClass hirClass, HirFunction method,
                                              List<String> types, List<String> descriptors) {
        StringBuilder detail = new StringBuilder();
        for (int index = 0; index < types.size(); index++) {
            if (index > 0) {
                detail.append("、");
            }
            detail.append('\'').append(displayTypeName(types.get(index))).append('\'');
            detail.append(' ').append(descriptors.get(index));
        }
        return locationPrefix(method) + "类 '" + hirClass.getName() + "' 的方法 '" + method.getName()
                + "' 同时匹配多个父类型的入口：" + detail
                + "；JVM 无法用同一个方法满足这些签名，请统一父类型声明或改名区分。";
    }

    /**
     * 生成"父类型要求 void、实现却声明了返回值"的诊断文本。
     *
     * @param hirClass 实现类
     * @param method 冲突的方法声明
     * @param type 命中的父类型 JVM 内部名
     * @param superTypeDescriptor 父类型成员的入口描述符
     * @param ownDescriptor 实现方法自身的入口描述符
     * @return 面向脚本作者的诊断文本
     */
    private String describeReturnTypeConflict(HirClass hirClass, HirFunction method, String type,
                                              String superTypeDescriptor, String ownDescriptor) {
        return locationPrefix(method) + "类 '" + hirClass.getName() + "' 的方法 '" + method.getName()
                + "' 声明了非 Unit 返回值（" + ownDescriptor + "），但父类型 '"
                + displayTypeName(type) + "' 的同一入口是 " + superTypeDescriptor
                + "；该方法无法实现该接口方法，请改为声明 Unit 或改名避开。";
    }

    /**
     * 把 JVM 内部名转换成诊断中可读的父类型名。
     * <p>脚本本地类会被编译进度-模块包，诊断里只保留脚本中书写的简单类名；Java 类型保留全限定名。</p>
     *
     * @param internalName 父类型的 JVM 内部名
     * @return 面向脚本作者的显示名
     */
    private String displayTypeName(String internalName) {
        if (internalName == null) {
            return "<unknown>";
        }
        String dotted = internalName.replace('/', '.');
        if (dotted.contains("runtime.generated.")) {
            return dotted.substring(dotted.lastIndexOf('.') + 1);
        }
        return dotted;
    }

    /**
     * 生成诊断文本的来源位置前缀。
     *
     * @param method 方法声明
     * @return 形如 {@code file:line: } 的前缀，位置缺失时为空串
     */
    private String locationPrefix(HirFunction method) {
        SourceLocation location = method.getLocation();
        if (location == null || location.getFile() == null) {
            return "";
        }
        return location.getFile() + ":" + location.getLine() + ": ";
    }

    /**
     * 判断实现方法能否直接采用父类型成员的入口描述符。
     * <p>参数列表必须完全一致，否则会改变本类调用点的实参类型；显式声明了非 Unit 返回值时，
     * 不能用 void 入口顶替，否则调用方会静默丢失返回值（这类签名冲突应另行诊断，不能悄悄改写）。</p>
     *
     * @param method 实现类中的方法声明
     * @param superTypeDescriptor 父类型成员入口描述符
     * @return 可以共用同一 JVM 入口时返回 true
     */
    private boolean canAdoptSuperTypeDescriptor(HirFunction method, String superTypeDescriptor) {
        int superClose = superTypeDescriptor.indexOf(')');
        if (superClose < 0) {
            return false;
        }
        if (method.getReturnType() != null && "V".equals(superTypeDescriptor.substring(superClose + 1))
                && hirTypeToMir(method.getReturnType()).getKind() != MirType.Kind.VOID) {
            return false;
        }
        String ownDescriptor = buildHirMethodDescriptor(method);
        int ownClose = ownDescriptor.indexOf(')');
        if (ownClose < 0) {
            return false;
        }
        return ownDescriptor.substring(0, ownClose + 1)
                .equals(superTypeDescriptor.substring(0, superClose + 1));
    }

    /**
     * 判断方法是否需要按父类型签名修正入口描述符。
     * <p>省略返回类型的方法一定需要修正；显式声明返回类型的 override 方法也要修正，
     * 否则接口声明的擦除类型（如 {@code Supplier.get(): Object}）与协变声明不一致。</p>
     *
     * @param method 待判断的方法声明
     * @return 需要按父类型签名修正时返回 true
     */
    private boolean needsSuperTypeDescriptor(HirFunction method) {
        if (method.getReturnType() == null) {
            return true;
        }
        return method.getModifiers().contains(Modifier.OVERRIDE);
    }

    /**
     * 判断给定 JVM 内部名是否为接口。
     *
     * @param internalName JVM 内部名
     * @return 属于 Nova 接口或 Java 接口时返回 true
     */
    private boolean isInterfaceType(String internalName) {
        if (internalName == null) {
            return false;
        }
        if (interfaceNames.contains(internalName)) {
            return true;
        }
        Class<?> javaType = resolveJavaClass(internalName);
        return javaType != null && javaType.isInterface();
    }

    /**
     * 在指定父类型上查找与给定方法同名同元数的成员并返回其入口描述符。
     * <p>Nova 类型按登记表解析；Java 类型通过反射取擦除后的真实签名，供实现类对齐 JVM 入口。</p>
     *
     * @param typeName 父类型的 JVM 内部名
     * @param method 实现类中的方法声明
     * @return 成员入口描述符；父类型没有对应成员时返回 null
     */
    private String resolveSuperTypeMemberDesc(String typeName, HirFunction method) {
        if (typeName == null) {
            return null;
        }
        int argumentCount = method.getParams().size();
        Map<String, String> novaDescs = novaMethodDescs.get(typeName);
        if (novaDescs != null) {
            String descriptor = novaDescs.get(method.getName());
            if (descriptor != null && countDescParams(descriptor) == argumentCount) {
                return descriptor;
            }
        }
        if (isKnownNovaType(typeName)) {
            return null;
        }
        Class<?> javaType = resolveJavaClass(typeName);
        if (javaType == null) {
            return null;
        }
        java.lang.reflect.Method javaMethod = findJavaMethod(javaType, method.getName(), argumentCount);
        if (javaMethod == null) {
            return null;
        }
        return buildJavaMethodDesc(javaMethod);
    }

    /**
     * 预登记所有带尾部默认值方法的降阶桥接入口描述符。
     * <p>调用点按实参个数选择入口，因此登记必须早于任何方法体降级；否则先降级的调用点只会看到全参数入口。</p>
     *
     * @param hirModule 当前编译组的 HIR 模块
     */
    private void registerDefaultArgumentBridgeDescs(HirModule hirModule) {
        for (HirDecl declaration : hirModule.getDeclarations()) {
            if (!(declaration instanceof HirClass)) {
                continue;
            }
            HirClass hirClass = (HirClass) declaration;
            String className = localClassInternalName(hirClass.getName());
            Map<String, String> methodDescs = novaMethodDescs.get(className);
            Map<String, List<String>> overloadDescs = novaMethodOverloadDescs.get(className);
            if (methodDescs == null || overloadDescs == null) {
                continue;
            }
            // 先快照声明入口：后登记的同名桥接入口不能被当成"已声明的同形入口"而互相压制。
            Map<String, List<String>> declaredOverloads = new HashMap<>();
            for (Map.Entry<String, List<String>> entry : overloadDescs.entrySet()) {
                declaredOverloads.put(entry.getKey(), new ArrayList<>(entry.getValue()));
            }
            for (HirFunction method : hirClass.getMethods()) {
                if (method.isExtensionFunction() || method.getName().startsWith("<")
                        || method.getBody() == null) {
                    continue;
                }
                String fullDescriptor = methodDescs.get(method.getName());
                List<String> overloads = overloadDescs.get(method.getName());
                if (fullDescriptor == null || overloads == null) {
                    continue;
                }
                Map<Integer, String> plan = planDefaultArgumentBridges(
                        method, fullDescriptor, declaredOverloads.get(method.getName()));
                for (String descriptor : plan.values()) {
                    if (!overloads.contains(descriptor)) {
                        overloads.add(descriptor);
                    }
                }
            }
        }
    }

    /**
     * 规划带尾部默认值方法的降阶桥接入口。
     * <p>每个入口从末尾向前逐个丢弃带默认值的参数，使省略这些实参的调用有精确元数的目标入口。</p>
     *
     * @param source 带默认值的源方法声明
     * @param fullDescriptor 源方法的完整入口描述符
     * @param declaredOverloads 同类同名的已声明入口描述符，用于跳过已存在的同形入口
     * @return 保留参数个数 → 入口描述符，按保留个数从多到少排列
     */
    private Map<Integer, String> planDefaultArgumentBridges(HirFunction source, String fullDescriptor,
                                                            List<String> declaredOverloads) {
        Map<Integer, String> plan = new LinkedHashMap<>();
        List<HirParam> parameters = source.getParams();
        if (parameters.isEmpty() || fullDescriptor == null) {
            return plan;
        }
        int close = fullDescriptor.indexOf(')');
        if (close < 0) {
            return plan;
        }
        MirType resultType = descriptorToMirType(fullDescriptor.substring(close + 1));
        for (int retained = parameters.size() - 1; retained >= 0; retained--) {
            HirParam omitted = parameters.get(retained);
            // 只有末尾连续带默认值的参数才能被省略；遇到 vararg 或必填参数即停止
            if (!omitted.hasDefaultValue() || omitted.isVararg()) {
                break;
            }
            List<MirType> parameterTypes = new ArrayList<>();
            for (int index = 0; index < retained; index++) {
                parameterTypes.add(hirTypeToMir(parameters.get(index).getType()));
            }
            String descriptor = MethodDescriptor.of(parameterTypes, resultType).toJvmDescriptorIntOnly();
            if (hasSameParameterList(declaredOverloads, descriptor)) {
                continue;
            }
            plan.put(retained, descriptor);
        }
        return plan;
    }

    /**
     * 判断已声明入口中是否已存在参数列表相同的入口描述符。
     *
     * @param descriptors 已声明的入口描述符
     * @param candidate 待检查的入口描述符
     * @return 参数列表相同时返回 true
     */
    private boolean hasSameParameterList(List<String> descriptors, String candidate) {
        if (descriptors == null) {
            return false;
        }
        int candidateClose = candidate.indexOf(')');
        if (candidateClose < 0) {
            return false;
        }
        String candidateParameters = candidate.substring(0, candidateClose + 1);
        for (String descriptor : descriptors) {
            if (descriptor == null) {
                continue;
            }
            int close = descriptor.indexOf(')');
            if (close < 0) {
                continue;
            }
            if (descriptor.substring(0, close + 1).equals(candidateParameters)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 收集同类同名方法的已声明入口描述符（不含自动生成的桥接入口）。
     *
     * @param hirClass 方法所属的 HIR 类
     * @param methodName 方法名
     * @return 已声明入口描述符列表
     */
    private List<String> declaredOverloadDescriptors(HirClass hirClass, String methodName) {
        List<String> descriptors = new ArrayList<>();
        for (HirFunction method : hirClass.getMethods()) {
            if (method.isExtensionFunction() || method.getName().startsWith("<")) {
                continue;
            }
            if (!method.getName().equals(methodName)) {
                continue;
            }
            descriptors.add(buildHirOverloadDescriptor(method));
        }
        return descriptors;
    }

    /**
     * 为带尾部默认值的方法生成降阶桥接入口。
     * <p>默认值在桥接入口内部求值，因此默认值表达式引用前置参数时仍在正确的局部变量环境中运行。
     * 实例方法用 INVOKEVIRTUAL、接口默认方法用 INVOKEINTERFACE、伴生对象等静态方法用 INVOKESTATIC 转发。</p>
     *
     * @param hirClass 方法所属的 HIR 类
     * @param source 带默认值的源方法声明
     * @param implementation 源方法的完整实现
     * @param owner 方法所属的 JVM 内部类名
     * @param methods 目标方法列表，桥接入口追加到此
     */
    private void addDefaultArgumentBridges(HirClass hirClass, HirFunction source, MirFunction implementation,
                                           String owner, List<MirFunction> methods) {
        String fullDescriptor = implementation.getOverrideDescriptor();
        if (fullDescriptor == null) {
            fullDescriptor = buildHirMethodDescriptor(source);
        }
        int close = fullDescriptor.indexOf(')');
        if (close < 0) {
            return;
        }
        Map<Integer, String> plan = planDefaultArgumentBridges(source, fullDescriptor,
                declaredOverloadDescriptors(hirClass, source.getName()));
        if (plan.isEmpty()) {
            return;
        }
        boolean isStatic = source.getModifiers().contains(Modifier.STATIC);
        boolean isInterfaceMethod = hirClass.getClassKind() == ClassKind.INTERFACE;
        List<HirParam> parameters = source.getParams();
        MirType resultType = descriptorToMirType(fullDescriptor.substring(close + 1));
        for (Map.Entry<Integer, String> entry : plan.entrySet()) {
            int retained = entry.getKey().intValue();
            List<MirParam> retainedParams = new ArrayList<>();
            for (int index = 0; index < retained; index++) {
                HirParam parameter = parameters.get(index);
                retainedParams.add(new MirParam(parameter.getName(), hirTypeToMir(parameter.getType())));
            }
            MirFunction bridge = new MirFunction(source.getName(), resultType, retainedParams,
                    source.getModifiers());
            bridge.setDefaultArgumentBridge(true);
            bridge.setOverrideDescriptor(entry.getValue());
            MirBuilder builder = new MirBuilder(bridge);
            functionScopes.put(bridge, new FunctionScopeState());
            // 静态入口没有接收者；其余形态在局部变量 0 处分配 this
            int receiver = isStatic ? -1 : builder.newLocal("this", MirType.ofObject(owner));
            int[] arguments = new int[parameters.size()];
            for (int index = 0; index < parameters.size(); index++) {
                HirParam parameter = parameters.get(index);
                arguments[index] = builder.newLocal(parameter.getName(), hirTypeToMir(parameter.getType()));
                if (index < retained) {
                    bindLocal(builder, parameter.getName(), arguments[index]);
                    continue;
                }
                // 省略的实参在桥接入口内按声明求值，前置参数此时仍是可用局部变量
                int value = lowerExpr(parameter.getDefaultValue(), builder);
                builder.emitMoveTo(value, arguments[index], source.getLocation());
                bindLocal(builder, parameter.getName(), arguments[index]);
            }
            int result;
            if (isStatic) {
                result = builder.emitInvokeStatic(owner + "|" + source.getName() + "|" + fullDescriptor,
                        arguments, resultType, source.getLocation());
            } else if (isInterfaceMethod) {
                result = builder.emitInvokeInterfaceDesc(receiver, source.getName(), arguments, owner,
                        fullDescriptor, resultType, source.getLocation());
            } else {
                result = builder.emitInvokeVirtualDesc(receiver, source.getName(), arguments, owner,
                        fullDescriptor, resultType, source.getLocation());
            }
            if (resultType.getKind() == MirType.Kind.VOID) {
                builder.emitReturnVoid(source.getLocation());
            } else {
                builder.emitReturn(result, source.getLocation());
            }
            methods.add(bridge);
        }
    }

    /**
     * 为带末尾默认参数的构造器生成默认参数桥接构造器，委托给完整构造器。
     *
     * <p>每个省略了末尾默认参数的构造器都会生成一个对应的 {@code <init>} 桥接方法，
     * 使得子类省略父类默认参数（包括跨文件 / 跨 REPL 继承与匿名子类）以及外部反射调用
     * 均可直接命中对应的 JVM 构造器，且保留显式次级构造器重载不被覆盖。
     */
    private void addDefaultConstructorBridges(HirClass hirClass, HirFunction source, String owner,
                                              Set<Integer> existingArities, List<MirFunction> methods) {
        if (source.hasDelegation() || hirClass.getClassKind() == ClassKind.INTERFACE
                || hirClass.getClassKind() == ClassKind.ENUM) {
            return;
        }
        List<HirParam> parameters = source.getParams();
        if (parameters.isEmpty()) {
            return;
        }
        int firstDefaultIndex = parameters.size();
        for (int i = parameters.size() - 1; i >= 0; i--) {
            HirParam p = parameters.get(i);
            if (p.hasDefaultValue() && !p.isVararg()) {
                firstDefaultIndex = i;
            } else {
                break;
            }
        }
        if (firstDefaultIndex >= parameters.size()) {
            return;
        }
        SourceLocation loc = source.getLocation();
        for (int retained = parameters.size() - 1; retained >= firstDefaultIndex; retained--) {
            if (existingArities.contains(retained)) {
                continue;
            }
            existingArities.add(retained);
            List<MirParam> retainedParams = new ArrayList<>(retained);
            for (int i = 0; i < retained; i++) {
                HirParam parameter = parameters.get(i);
                retainedParams.add(new MirParam(parameter.getName(), hirTypeToMir(parameter.getType())));
            }
            MirFunction bridge = new MirFunction("<init>", MirType.ofVoid(),
                    retainedParams, source.getModifiers());
            bridge.setDefaultArgumentBridge(true);
            MirBuilder builder = new MirBuilder(bridge);
            functionScopes.put(bridge, new FunctionScopeState());
            BasicBlock entryBlock = builder.getCurrentBlock();
            builder.newLocal("this", MirType.ofObject(owner));
            int[] delegLocals = new int[parameters.size()];
            for (int i = 0; i < retained; i++) {
                HirParam parameter = parameters.get(i);
                delegLocals[i] = builder.newLocal(parameter.getName(), hirTypeToMir(parameter.getType()));
                bindLocal(builder, parameter.getName(), delegLocals[i]);
            }
            for (int i = retained; i < parameters.size(); i++) {
                HirParam parameter = parameters.get(i);
                int argLocal = builder.newLocal(parameter.getName(), hirTypeToMir(parameter.getType()));
                delegLocals[i] = argLocal;
                int blocksBefore = bridge.getBlocks().size();
                int instsBefore = entryBlock.getInstructions().size();
                int value = lowerExpr(parameter.getDefaultValue(), builder);
                if (bridge.getBlocks().size() > blocksBefore) {
                    // 多基本块默认表达式（如 if/when）不可直接内联到 this.<init> 前；
                    // 回退传递 null，由完整构造器体内的 null 检查分支求值。
                    while (bridge.getBlocks().size() > blocksBefore) {
                        bridge.getBlocks().remove(bridge.getBlocks().size() - 1);
                    }
                    List<MirInst> entryInsts = entryBlock.getInstructions();
                    while (entryInsts.size() > instsBefore) {
                        entryInsts.remove(entryInsts.size() - 1);
                    }
                    builder.switchToBlock(entryBlock);
                    int nullConst = builder.emitConstNull(loc);
                    builder.emitMoveTo(nullConst, argLocal, loc);
                } else {
                    builder.emitMoveTo(value, argLocal, loc);
                }
                bindLocal(builder, parameter.getName(), argLocal);
            }
            builder.emitReturnVoid(loc);
            bridge.setDelegationArgLocals(delegLocals);
            bridge.setDelegationClassName(owner);
            methods.add(bridge);
        }
    }

    /**
     * 将超类构造器调用实参降级并挂载到目标构造器元数据中。
     *
     * <p>统一覆盖有显式构造器与无显式构造器两种路径：支持全部字面量类型及任意单块表达式，
     * 并在存在 Nova 父类但未显式传入实参时写入空实参数组以触发父类的无参或默认桥接构造器。
     */
    private void attachSuperConstructorCall(MirFunction ctor, String ownerClass,
                                            List<Expression> superConstructorArgs,
                                            SourceLocation loc) {
        String superName = classSuperClass.get(ownerClass);
        boolean hasArgs = superConstructorArgs != null && !superConstructorArgs.isEmpty();
        if (!hasArgs && superName == null) {
            return;
        }
        if (!hasArgs) {
            ctor.setSuperInitArgLocals(new int[0]);
            ctor.setSuperClassName(superName);
            return;
        }
        int[] superArgLocals = new int[superConstructorArgs.size()];
        BasicBlock entry = ctor.getBlocks().isEmpty() ? null : ctor.getBlocks().get(0);
        List<MirInst> prependInsts = new ArrayList<>();
        int maxParamLocalIndex = ctor.getParams().size();
        for (int i = 0; i < superConstructorArgs.size(); i++) {
            Expression arg = superConstructorArgs.get(i);
            if (arg instanceof Identifier) {
                String varName = ((Identifier) arg).getName();
                int found = -1;
                for (MirLocal local : ctor.getLocals()) {
                    if (local.getIndex() >= 1 && local.getIndex() <= maxParamLocalIndex
                            && local.getName().equals(varName)) {
                        found = local.getIndex();
                        break;
                    }
                }
                if (found >= 0) {
                    superArgLocals[i] = found;
                    continue;
                }
            }
            if (entry != null) {
                BasicBlock tmpBlock = ctor.newBlock();
                MirBuilder argBuilder = new MirBuilder(ctor, tmpBlock);
                int result = lowerExpr(arg, argBuilder);
                superArgLocals[i] = result;
                prependInsts.addAll(tmpBlock.getInstructions());
                ctor.getBlocks().remove(tmpBlock);
            } else {
                int dest = ctor.newLocal("$sarg" + i, MirType.ofObject("java/lang/Object"));
                superArgLocals[i] = dest;
                prependInsts.add(new MirInst(MirOp.CONST_NULL, dest, null, null, loc));
            }
        }
        if (!prependInsts.isEmpty() && entry != null) {
            entry.getInstructions().addAll(0, prependInsts);
        }
        ctor.setSuperInitArgLocals(superArgLocals);
        if (superName != null) {
            ctor.setSuperClassName(superName);
        }
    }

    /** 生成枚举 name() 方法：返回 this.$name */
    /**
     * 扩展属性 getter：静态函数，$this 为接收者，返回初始化表达式的值。
     * 例如 val String.len = this.length() → fun $extProp$...$len($this: String) = $this.length()
     */
    private MirFunction lowerExtensionPropertyGetter(HirField field, String receiverType, String funcName) {
        List<MirParam> params = Collections.singletonList(
                new MirParam("$this", MirType.ofObject(receiverType)));
        MirFunction func = new MirFunction(funcName,
                hirTypeToMir(field.getType()), params, EnumSet.of(Modifier.PUBLIC, Modifier.STATIC));
        func.setOverrideDescriptor("(L" + receiverType + ";)" + hirTypeToMir(field.getType()).getDescriptor());
        MirBuilder builder = new MirBuilder(func);
        // local 0 = $this (接收者)
        builder.newLocal("$this", MirType.ofObject(receiverType));
        // 初始化表达式中的 this 引用映射到 $this
        // HirToMirLowering 的 lowerVarRef 会把 "this" 解析到 local 0（名为 "$this"）
        // 但标准的 lowerVarRef 查找 "this" 不会匹配 "$this"，所以需要额外添加 "this" 别名
        builder.newLocal("this", MirType.ofObject(receiverType));
        builder.emitMoveTo(0, 1, field.getLocation()); // this = $this
        int result = field.hasCustomGetter()
                ? lowerNode(field.getGetterBody(), builder) : lowerExpr(field.getInitializer(), builder);
        if (!builder.getCurrentBlock().hasTerminator()) {
            builder.emitReturn(result, field.getLocation());
        }
        return func;
    }

    private MirFunction generateEnumNameMethod(String className) {
        MirFunction func = new MirFunction("name", MirType.ofObject("java/lang/Object"),
                Collections.emptyList(), EnumSet.noneOf(Modifier.class));
        MirBuilder builder = new MirBuilder(func);
        builder.newLocal("this", MirType.ofObject(className));
        int nameVal = builder.emitGetField(0, "$name",
                MirType.ofObject("java/lang/Object"), null);
        builder.emitReturn(nameVal, null);
        return func;
    }

    /** 生成枚举 ordinal() 方法：返回 this.$ordinal */
    private MirFunction generateEnumOrdinalMethod(String className) {
        MirFunction func = new MirFunction("ordinal", MirType.ofObject("java/lang/Object"),
                Collections.emptyList(), EnumSet.noneOf(Modifier.class));
        MirBuilder builder = new MirBuilder(func);
        builder.newLocal("this", MirType.ofObject(className));
        int ordinalVal = builder.emitGetField(0, "$ordinal",
                MirType.ofObject("java/lang/Object"), null);
        builder.emitReturn(ordinalVal, null);
        return func;
    }

    /**
     * @param ownerClass 如果非 null，表示这是类的实例方法/构造器，在局部变量 0 处分配 this
     */
    private MirFunction lowerFunction(HirFunction hirFunc, String ownerClass) {
        List<MirParam> params = new ArrayList<>();
        for (HirParam p : hirFunc.getParams()) {
            // vararg 参数运行时是 List，类型用 Object
            MirType paramType = p.isVararg()
                    ? MirType.ofObject("java/lang/Object")
                    : hirTypeToMir(p.getType());
            params.add(new MirParam(p.getName(), paramType, p.getDefaultValue() != null));
        }

        MirType returnType;
        if (hirFunc.getReturnType() != null) {
            returnType = hirTypeToMir(hirFunc.getReturnType());
        } else if (hirFunc.getBody() != null) {
            // 有 body（expression body 或 block body）无显式返回类型 → 默认 Object
            // block body 可能包含显式 return value 语句，不能假设为 void
            returnType = MirType.ofObject("java/lang/Object");
        } else {
            // 无 body（抽象方法）→ void
            returnType = MirType.ofVoid();
        }
        // 脚本模式: main() 返回 Object（最后一个表达式的值）
        if (scriptMode && "main".equals(hirFunc.getName()) && returnType.getKind() == MirType.Kind.VOID) {
            returnType = MirType.ofObject("java/lang/Object");
        }

        Set<Modifier> funcModifiers = hirFunc.getModifiers();
        // 无 body 的方法标记为 ABSTRACT（接口抽象方法在 Parser 中无显式 abstract 关键字）
        if (hirFunc.getBody() == null && !funcModifiers.contains(Modifier.ABSTRACT)) {
            funcModifiers = new HashSet<>(funcModifiers);
            funcModifiers.add(Modifier.ABSTRACT);
        }
        MirFunction func = new MirFunction(hirFunc.getName(), returnType,
                params, funcModifiers);
        if (!hirFunc.getParams().isEmpty()) {
            HirParam lastParameter = hirFunc.getParams().get(hirFunc.getParams().size() - 1);
            func.setVararg(lastParameter.isVararg());
        }
        func.setMemoized(hasAnnotation(hirFunc.getAnnotations(), "memoized", "memoize")
                && ownerClass == null && !hirFunc.isConstructor() && !hirFunc.hasReifiedTypeParams());
        if (hirFunc.getAnnotations() != null && !hirFunc.getAnnotations().isEmpty()) {
            func.setHirAnnotations(hirFunc.getAnnotations());
        }
        if (hirFunc.getTypeParams() != null && !hirFunc.getTypeParams().isEmpty()) {
            func.setTypeParams(hirFunc.getTypeParams());
            currentFunctionTypeParams = new HashSet<>(hirFunc.getTypeParams());
        } else {
            currentFunctionTypeParams = Collections.emptySet();
        }
        MirBuilder builder = new MirBuilder(func);
        scopeCallableLocals.put(func, new HashSet<Integer>());
        functionScopes.put(func, new FunctionScopeState());
        scriptExportedVars.clear();

        // 实例方法/构造器：在索引 0 处分配 this
        if (ownerClass != null) {
            builder.newLocal("this", MirType.ofObject(ownerClass));
        }

        // 为参数分配局部变量
        for (int i = 0; i < params.size(); i++) {
            MirParam p = params.get(i);
            int paramLocal = builder.newLocal(p.getName(), p.getType());
            bindLocal(builder, p.getName(), paramLocal);
            // 形参在未标注类型时是动态值，仍可能在调用点传入 receiver lambda。
            // 仅限制为 FunctionType 会把 `fun Any.run(block) = this.block()` 错降为普通成员调用；
            // 但普通局部变量不会经过这里，因此不会重现 ArrayList 同名误判。
            markScopeCallableLocal(builder, paramLocal);
        }

        // 为 reified 类型参数分配 __reified_T 局部变量（运行时绑定实际类型名）
        for (String tp : currentFunctionTypeParams) {
            builder.newLocal("__reified_" + tp, MirType.ofObject("java/lang/String"));
        }

        // 默认参数：在函数体开头生成 null 检查 + 默认值赋值
        // 当函数被跨 evalRepl 调用且调用方缺少默认参数信息时，参数为 null
        for (int i = 0; i < hirFunc.getParams().size(); i++) {
            HirParam hp = hirFunc.getParams().get(i);
            if (hp.hasDefaultValue()) {
                int paramLocalIdx = (ownerClass != null ? 1 : 0) + i;
                SourceLocation loc = hirFunc.getLocation();
                // if (param == null) param = defaultValue
                int nullConst = builder.emitConstNull(loc);
                int cmpResult = builder.emitBinary(BinaryOp.EQ, paramLocalIdx, nullConst,
                        MirType.ofBoolean(), loc);
                BasicBlock defaultBlock = builder.newBlock();
                BasicBlock afterBlock = builder.newBlock();
                builder.emitBranch(cmpResult, defaultBlock.getId(), afterBlock.getId(), loc);
                builder.switchToBlock(defaultBlock);
                int defaultVal = lowerExpr(hp.getDefaultValue(), builder);
                builder.emitMoveTo(defaultVal, paramLocalIdx, loc);
                builder.emitGoto(afterBlock.getId(), loc);
                builder.switchToBlock(afterBlock);
            }
        }

        // 记录 body 起始块 ID（默认参数检查之后的块，构造器用于 SET_FIELD 插入位置）
        func.setBodyStartBlockId(builder.getCurrentBlock().getId());

        // 降级函数体
        if (hirFunc.getBody() != null) {
            int savedScopeDepth = blockScopeDepth;
            blockScopeDepth = 0;
            long bodyStart = NovaCompileProfile.start();
            int result = lowerNode(hirFunc.getBody(), builder);
            NovaCompileProfile.add("hir-to-mir.function-body", bodyStart);
            blockScopeDepth = savedScopeDepth;
            // 确保最后有 return
            if (!builder.getCurrentBlock().hasTerminator()) {
                if (returnType.getKind() != MirType.Kind.VOID && result >= 0) {
                    builder.emitReturn(result, hirFunc.getLocation());
                } else if (returnType.getKind() != MirType.Kind.VOID) {
                    // 返回类型为 Object 但无显式结果值 → 返回 null
                    int nullVal = builder.emitConstNull(hirFunc.getLocation());
                    builder.emitReturn(nullVal, hirFunc.getLocation());
                } else {
                    builder.emitReturnVoid(hirFunc.getLocation());
                }
            }
        } else {
            builder.emitReturnVoid(hirFunc.getLocation());
        }

        return func;
    }

    /**
     * 为具有自定义 getter 的属性生成合成方法: get$fieldName()
     */
    private MirFunction generatePropertyGetter(HirField field, String ownerClass) {
        MirType returnType = MirType.ofObject("java/lang/Object");
        MirFunction func = new MirFunction("get$" + field.getName(), returnType,
                Collections.emptyList(), field.getModifiers());
        MirBuilder builder = new MirBuilder(func);
        builder.newLocal("this", MirType.ofObject(ownerClass));

        int savedScopeDepth = blockScopeDepth;
        blockScopeDepth = 0;
        int result = lowerNode(field.getGetterBody(), builder);
        blockScopeDepth = savedScopeDepth;
        if (!builder.getCurrentBlock().hasTerminator()) {
            if (result >= 0) {
                builder.emitReturn(result, field.getLocation());
            } else {
                int nullVal = builder.emitConstNull(field.getLocation());
                builder.emitReturn(nullVal, field.getLocation());
            }
        }
        return func;
    }

    /**
     * 为具有自定义 setter 的属性生成合成方法: set$fieldName(value)
     */
    private MirFunction generatePropertySetter(HirField field, String ownerClass) {
        List<MirParam> params = new ArrayList<>();
        String paramName = field.getSetterParam() != null ? field.getSetterParam().getName() : "value";
        params.add(new MirParam(paramName, MirType.ofObject("java/lang/Object")));

        MirFunction func = new MirFunction("set$" + field.getName(), MirType.ofVoid(),
                params, field.getModifiers());
        MirBuilder builder = new MirBuilder(func);
        functionScopes.put(func, new FunctionScopeState());
        builder.newLocal("this", MirType.ofObject(ownerClass));
        int paramLocal = builder.newLocal(paramName, MirType.ofObject("java/lang/Object"));
        bindLocal(builder, paramName, paramLocal);

        int savedScopeDepth = blockScopeDepth;
        blockScopeDepth = 0;
        lowerNode(field.getSetterBody(), builder);
        blockScopeDepth = savedScopeDepth;
        if (!builder.getCurrentBlock().hasTerminator()) {
            builder.emitReturnVoid(field.getLocation());
        }
        return func;
    }

    /**
     * 扩展函数编译为静态方法，接收者作为第一个参数 $this。
     * fun Int.double() = this * 2  →  static Object double(Object $this)
     * 函数体中 ThisExpr 解析到 local 0 = $this (receiver)。
     */
    private MirFunction lowerExtensionFunction(HirFunction hirFunc, String ownerClass) {
        List<MirParam> params = new ArrayList<>();
        // 接收者作为第一个参数（使用实际类型以支持原始类型描述符）
        MirType receiverType = hirFunc.getReceiverType() != null
                ? hirTypeToMir(hirFunc.getReceiverType())
                : MirType.ofObject("java/lang/Object");
        params.add(new MirParam("$this", receiverType));
        for (HirParam p : hirFunc.getParams()) {
            params.add(new MirParam(p.getName(), hirTypeToMir(p.getType()), p.getDefaultValue() != null));
        }

        MirType returnType;
        if (hirFunc.getReturnType() != null) {
            returnType = hirTypeToMir(hirFunc.getReturnType());
        } else if (hirFunc.getBody() != null) {
            // block body 可能包含显式 return value 语句
            returnType = MirType.ofObject("java/lang/Object");
        } else {
            returnType = MirType.ofVoid();
        }

        Set<Modifier> mods = EnumSet.noneOf(Modifier.class);
        mods.addAll(hirFunc.getModifiers());
        mods.add(Modifier.STATIC);

        MirFunction func = new MirFunction(hirFunc.getName(), returnType, params, mods);
        scopeCallableLocals.put(func, new HashSet<Integer>());

        // 计算并设置原始类型描述符（静态方法可安全使用原始类型）
        String nativeDesc = buildNativeStaticDescriptor(func);
        func.setOverrideDescriptor(nativeDesc);

        MirBuilder builder = new MirBuilder(func);
        functionScopes.put(func, new FunctionScopeState());

        // 静态方法: 不分配 class this，参数直接从 local 0 开始
        // local 0 = $this (receiver)，后续为普通参数
        for (int i = 0; i < params.size(); i++) {
            MirParam p = params.get(i);
            int local = builder.newLocal(p.getName(), p.getType());
            if (i > 0) {
                bindLocal(builder, p.getName(), local);
                // $this 是扩展接收者；其余形参可在 this.block() 语法中作为动态 callable 使用。
                markScopeCallableLocal(builder, local);
            }
        }

        // 默认参数：在函数体开头生成 null 检查 + 默认值赋值
        // 扩展函数: local 0 = $this (receiver)，local 1+ = 普通参数
        for (int i = 0; i < hirFunc.getParams().size(); i++) {
            HirParam hp = hirFunc.getParams().get(i);
            if (hp.hasDefaultValue()) {
                int paramLocalIdx = 1 + i; // $this 占 local 0
                SourceLocation loc = hirFunc.getLocation();
                // if (param == null) param = defaultValue
                int nullConst = builder.emitConstNull(loc);
                int cmpResult = builder.emitBinary(BinaryOp.EQ, paramLocalIdx, nullConst,
                        MirType.ofBoolean(), loc);
                BasicBlock defaultBlock = builder.newBlock();
                BasicBlock afterBlock = builder.newBlock();
                builder.emitBranch(cmpResult, defaultBlock.getId(), afterBlock.getId(), loc);
                builder.switchToBlock(defaultBlock);
                int defaultVal = lowerExpr(hp.getDefaultValue(), builder);
                builder.emitMoveTo(defaultVal, paramLocalIdx, loc);
                builder.emitGoto(afterBlock.getId(), loc);
                builder.switchToBlock(afterBlock);
            }
        }

        // 降级函数体 — ThisExpr 返回 local 0 = $this (receiver)
        if (hirFunc.getBody() != null) {
            int result = lowerNode(hirFunc.getBody(), builder);
            if (!builder.getCurrentBlock().hasTerminator()) {
                if (returnType.getKind() != MirType.Kind.VOID && result >= 0) {
                    builder.emitReturn(result, hirFunc.getLocation());
                } else if (returnType.getKind() != MirType.Kind.VOID) {
                    // 返回类型为 Object 但无显式结果值 → 返回 null
                    int nullVal = builder.emitConstNull(hirFunc.getLocation());
                    builder.emitReturn(nullVal, hirFunc.getLocation());
                } else {
                    builder.emitReturnVoid(hirFunc.getLocation());
                }
            }
        } else {
            builder.emitReturnVoid(hirFunc.getLocation());
        }

        return func;
    }

    /**
     * 降级构造函数：在函数体之前插入参数到字段的赋值。
     */
    private MirFunction lowerConstructor(HirFunction hirFunc, String ownerClass,
                                          List<HirField> classFields,
                                          List<Expression> superConstructorArgs,
                                          List<AstNode> instanceInitializers) {
        MirFunction func = lowerFunction(hirFunc, ownerClass);

        // 超类构造器调用: super(arg1, arg2, ...) 或无参 super()
        if (!hirFunc.hasDelegation()) {
            attachSuperConstructorCall(func, ownerClass, superConstructorArgs, hirFunc.getLocation());
        }

        // 次级构造器: 委托到 this(...)，不插入 SET_FIELD（由被委托的构造器负责）
        if (hirFunc.hasDelegation()) {
            SourceLocation loc = hirFunc.getLocation();
            List<Expression> delegationExprs = hirFunc.getDelegationArgs();
            // lowerFunction 已将构造器体降级到 blocks 中。
            // 创建独立的 delegation block 并放到 position 0，body blocks 保留在 position 1+。
            // 这样 MirInterpreter 可以先执行 delegation args，调用委托构造器，再执行 body。
            // 记住原始 entry block（body 块入口），用于添加 GOTO 终止器
            BasicBlock originalEntry = func.getBlocks().isEmpty() ? null : func.getBlocks().get(0);
            BasicBlock delegBlock = func.newBlock(); // ID = 当前 blocks 数量（不与 body blocks 冲突）
            MirBuilder delegBuilder = new MirBuilder(func, delegBlock);

            int[] delegationLocals = new int[delegationExprs.size()];
            for (int i = 0; i < delegationExprs.size(); i++) {
                delegationLocals[i] = lowerExpr(delegationExprs.get(i), delegBuilder);
            }
            func.setDelegationArgLocals(delegationLocals);
            func.setDelegationClassName(ownerClass);

            // 添加终止器: GOTO 到 body block（确保 DeadBlockElimination 不会删除后续块）
            if (originalEntry != null) {
                delegBuilder.emitGoto(originalEntry.getId(), loc);
            } else {
                delegBuilder.emitReturnVoid(loc);
            }

            // 将 delegation block 从末尾移到 position 0（body blocks 在 position 1+）
            func.getBlocks().remove(func.getBlocks().size() - 1);
            func.getBlocks().add(0, delegBlock);
            return func;
        }

        // 主构造器: 插入 SET_FIELD 指令（将构造参数存储到对应字段）
        Set<String> fieldNames = new HashSet<>();
        for (HirField f : classFields) {
            fieldNames.add(f.getName());
        }
        int paramFieldStoreCount = 0;
        if (!classFields.isEmpty() && !func.getBlocks().isEmpty()) {
            // 使用 body 起始块（默认参数处理之后的块），确保 SET_FIELD 在默认值赋值之后执行
            BasicBlock bodyBlock = func.getBlocks().get(func.getBodyStartBlockId());
            List<MirInst> fieldStores = new ArrayList<>();
            SourceLocation loc = hirFunc.getLocation();

            for (MirLocal local : func.getLocals()) {
                if (!"this".equals(local.getName()) && fieldNames.contains(local.getName())) {
                    fieldStores.add(new MirInst(MirOp.SET_FIELD, -1,
                            new int[]{0, local.getIndex()}, local.getName(), loc));
                }
            }
            if (!fieldStores.isEmpty()) {
                bodyBlock.getInstructions().addAll(0, fieldStores);
                paramFieldStoreCount = fieldStores.size();
            }
        }

        // 有序字段初始化器 + init 块
        // 正确执行顺序: SET_FIELD 参数 → instanceInitializers → 构造器 body
        if (instanceInitializers != null && !instanceInitializers.isEmpty()
                && !func.getBlocks().isEmpty()) {
            BasicBlock bodyBlock = func.getBlocks().get(func.getBodyStartBlockId());
            List<MirInst> allInsts = bodyBlock.getInstructions();
            // 分离: 参数 SET_FIELD（保留在前面）和 body 指令（移到初始化器之后）
            List<MirInst> bodyInsts = new ArrayList<>(allInsts.subList(paramFieldStoreCount, allInsts.size()));
            allInsts.subList(paramFieldStoreCount, allInsts.size()).clear();
            MirTerminator savedTerminator = bodyBlock.getTerminator();
            bodyBlock.setTerminator(null);
            MirBuilder initBuilder = new MirBuilder(func, bodyBlock);
            SourceLocation loc = hirFunc.getLocation();
            for (AstNode initNode : instanceInitializers) {
                if (initNode instanceof HirField) {
                    HirField f = (HirField) initNode;
                    if (f.getInitializer() != null && !f.getModifiers().contains(Modifier.STATIC)) {
                        int initVal = lowerNode(f.getInitializer(), initBuilder);
                        initBuilder.emitSetField(0, f.getName(), initVal, f.getLocation());
                    }
                } else {
                    // init 块体: lower 为 MIR 指令
                    lowerNode(initNode, initBuilder);
                }
            }
            // 在初始化器之后追加 body 指令
            initBuilder.getCurrentBlock().getInstructions().addAll(bodyInsts);
            // 恢复终止指令
            if (initBuilder.getCurrentBlock().getTerminator() == null) {
                if (savedTerminator != null) {
                    initBuilder.getCurrentBlock().setTerminator(savedTerminator);
                } else {
                    initBuilder.emitReturnVoid(loc);
                }
            }
        }

        return func;
    }

    /**
     * 解析次级构造器的委托链：[当前次级, 中间次级..., 主构造器]。
     * 返回 null 表示无法解析（循环、arity 歧义等）。
     */
    private List<HirFunction> resolveConstructorChain(HirFunction start,
                                                       List<HirFunction> allCtors) {
        List<HirFunction> chain = new ArrayList<>();
        Set<HirFunction> visited = new HashSet<>();
        HirFunction current = start;
        while (current.hasDelegation()) {
            if (!visited.add(current)) return null;
            chain.add(current);
            int targetArity = current.getDelegationArgs().size();
            HirFunction target = null;
            int matchCount = 0;
            for (HirFunction c : allCtors) {
                if (c == current) continue;
                if (c.getParams().size() == targetArity) {
                    target = c;
                    matchCount++;
                }
            }
            if (target == null || matchCount > 1) return null;
            current = target;
        }
        chain.add(current);
        return chain;
    }

    /**
     * 尝试将次级构造器的委托链在 lowering 阶段内联展平。
     * 成功时直接修改 func 的 blocks 并清除 delegation 标记；失败时不做任何修改。
     */
    private void tryInlineConstructorDelegation(HirFunction hirFunc, MirFunction func,
                                                 List<HirFunction> allCtors,
                                                 List<HirField> classFields,
                                                 List<AstNode> instanceInitializers) {
        List<HirFunction> chain = resolveConstructorChain(hirFunc, allCtors);
        if (chain == null || chain.size() < 2) return;

        // 逐级构建参数映射：paramName → localIndex in func
        Map<String, Integer> paramMap = new HashMap<>();
        for (MirLocal local : func.getLocals()) {
            if (!"this".equals(local.getName())) {
                paramMap.put(local.getName(), local.getIndex());
            }
        }

        SourceLocation loc = hirFunc.getLocation();
        List<MirInst> constInsts = new ArrayList<>();
        int[] finalArgLocals = null;

        for (int ci = 0; ci < chain.size() - 1; ci++) {
            HirFunction ctor = chain.get(ci);
            HirFunction target = chain.get(ci + 1);
            List<Expression> delegArgs = ctor.getDelegationArgs();
            int[] argLocals = new int[delegArgs.size()];

            for (int i = 0; i < delegArgs.size(); i++) {
                Expression arg = delegArgs.get(i);
                if (arg instanceof Identifier) {
                    String name = ((Identifier) arg).getName();
                    Integer mapped = paramMap.get(name);
                    if (mapped == null) return;
                    argLocals[i] = mapped;
                } else if (arg instanceof Literal) {
                    Literal lit = (Literal) arg;
                    int dest = func.newLocal("$deleg" + ci + "_" + i,
                            MirType.ofObject("java/lang/Object"));
                    argLocals[i] = dest;
                    switch (lit.getKind()) {
                        case INT:
                            constInsts.add(new MirInst(MirOp.CONST_INT, dest,
                                    null, lit.getValue(), loc));
                            break;
                        case LONG:
                            constInsts.add(new MirInst(MirOp.CONST_LONG, dest,
                                    null, lit.getValue(), loc));
                            break;
                        case STRING:
                            constInsts.add(new MirInst(MirOp.CONST_STRING, dest,
                                    null, lit.getValue(), loc));
                            break;
                        case BOOLEAN:
                            constInsts.add(new MirInst(MirOp.CONST_BOOL, dest,
                                    null, lit.getValue(), loc));
                            break;
                        case DOUBLE:
                            constInsts.add(new MirInst(MirOp.CONST_DOUBLE, dest,
                                    null, lit.getValue(), loc));
                            break;
                        case FLOAT:
                            constInsts.add(new MirInst(MirOp.CONST_FLOAT, dest,
                                    null, lit.getValue(), loc));
                            break;
                        case NULL:
                            constInsts.add(new MirInst(MirOp.CONST_NULL, dest,
                                    null, null, loc));
                            break;
                        default:
                            return; // fallback
                    }
                } else {
                    return; // 复杂表达式，fallback
                }
            }

            finalArgLocals = argLocals;

            // 为下一级构建参数映射
            if (ci < chain.size() - 2) {
                paramMap.clear();
                List<HirParam> targetParams = target.getParams();
                for (int pi = 0; pi < targetParams.size(); pi++) {
                    paramMap.put(targetParams.get(pi).getName(), argLocals[pi]);
                }
            }
        }

        if (finalArgLocals == null) return;

        // 生成 SET_FIELD：主构造器参数 → 字段
        HirFunction primary = chain.get(chain.size() - 1);
        Set<String> fieldNames = new HashSet<>();
        for (HirField f : classFields) {
            fieldNames.add(f.getName());
        }
        List<MirInst> fieldStores = new ArrayList<>();
        List<HirParam> primaryParams = primary.getParams();
        for (int pi = 0; pi < primaryParams.size(); pi++) {
            String pName = primaryParams.get(pi).getName();
            if (fieldNames.contains(pName) && pi < finalArgLocals.length) {
                fieldStores.add(new MirInst(MirOp.SET_FIELD, -1,
                        new int[]{0, finalArgLocals[pi]}, pName, loc));
            }
        }

        // 重组 blocks：移除 delegation block（当前 block 0），保留 body blocks
        List<BasicBlock> blocks = func.getBlocks();
        if (blocks.isEmpty()) return;
        blocks.remove(0); // 移除 delegation block

        BasicBlock bodyBlock;
        if (blocks.isEmpty()) {
            bodyBlock = func.newBlock();
        } else {
            bodyBlock = blocks.get(0);
        }

        // 在 body 最前面插入: CONST 指令 + SET_FIELD
        List<MirInst> allPrepend = new ArrayList<>(constInsts.size() + fieldStores.size());
        allPrepend.addAll(constInsts);
        allPrepend.addAll(fieldStores);
        bodyBlock.getInstructions().addAll(0, allPrepend);
        int paramFieldStoreCount = allPrepend.size();

        // instanceInitializers（复用主构造器路径的逻辑）
        if (instanceInitializers != null && !instanceInitializers.isEmpty()) {
            List<MirInst> allInsts = bodyBlock.getInstructions();
            List<MirInst> bodyInsts = new ArrayList<>(
                    allInsts.subList(paramFieldStoreCount, allInsts.size()));
            allInsts.subList(paramFieldStoreCount, allInsts.size()).clear();
            MirTerminator savedTerminator = bodyBlock.getTerminator();
            bodyBlock.setTerminator(null);
            MirBuilder initBuilder = new MirBuilder(func, bodyBlock);
            for (AstNode initNode : instanceInitializers) {
                if (initNode instanceof HirField) {
                    HirField f = (HirField) initNode;
                    if (f.getInitializer() != null
                            && !f.getModifiers().contains(Modifier.STATIC)) {
                        int initVal = lowerNode(f.getInitializer(), initBuilder);
                        initBuilder.emitSetField(0, f.getName(), initVal, f.getLocation());
                    }
                } else {
                    lowerNode(initNode, initBuilder);
                }
            }
            initBuilder.getCurrentBlock().getInstructions().addAll(bodyInsts);
            if (initBuilder.getCurrentBlock().getTerminator() == null) {
                if (savedTerminator != null) {
                    initBuilder.getCurrentBlock().setTerminator(savedTerminator);
                } else {
                    initBuilder.emitReturnVoid(loc);
                }
            }
        }

        // 清除 delegation 标记 → 运行时不再走委托路径
        func.setDelegationArgLocals(null);
    }

    /**
     * 为无显式构造器的类生成合成构造器，编译字段默认值初始化。
     * 返回 null 表示无需合成（没有字段初始化器）。
     */
    private MirFunction generateFieldInitConstructor(HirClass hirClass, String className) {
        // 优先使用有序初始化列表（字段初始化器 + init 块）
        List<AstNode> instanceInitializers = hirClass.getInstanceInitializers();
        if (instanceInitializers != null && !instanceInitializers.isEmpty()) {
            MirFunction ctor = new MirFunction("<init>", MirType.ofVoid(),
                    Collections.emptyList(), EnumSet.of(Modifier.PUBLIC));
            MirBuilder builder = new MirBuilder(ctor);
            builder.newLocal("this", MirType.ofObject(className));
            for (AstNode initNode : instanceInitializers) {
                if (initNode instanceof HirField) {
                    HirField f = (HirField) initNode;
                    if (f.getInitializer() != null && !f.getModifiers().contains(Modifier.STATIC)) {
                        int initVal = lowerNode(f.getInitializer(), builder);
                        builder.emitSetField(0, f.getName(), initVal, f.getLocation());
                    }
                } else {
                    lowerNode(initNode, builder);
                }
            }
            builder.emitReturnVoid(hirClass.getLocation());
            return ctor;
        }

        // 回退：仅字段初始化器
        boolean hasInit = false;
        for (HirField f : hirClass.getFields()) {
            if (f.getInitializer() != null && !f.getModifiers().contains(Modifier.STATIC)) {
                hasInit = true;
                break;
            }
        }
        if (!hasInit) return null;

        MirFunction ctor = new MirFunction("<init>", MirType.ofVoid(),
                Collections.emptyList(), EnumSet.of(Modifier.PUBLIC));
        MirBuilder builder = new MirBuilder(ctor);
        builder.newLocal("this", MirType.ofObject(className));
        SourceLocation loc = hirClass.getLocation();

        for (HirField f : hirClass.getFields()) {
            if (f.getInitializer() != null && !f.getModifiers().contains(Modifier.STATIC)) {
                int initVal = lowerNode(f.getInitializer(), builder);
                builder.emitSetField(0, f.getName(), initVal, loc);
            }
        }

        builder.emitReturnVoid(loc);
        return ctor;
    }

    /**
     * 为有静态字段初始化器的类生成 <clinit>（如 companion object 字段）。
     */
    private MirFunction generateStaticFieldClinit(HirClass hirClass, String className) {
        boolean hasStaticInit = false;
        for (HirField f : hirClass.getFields()) {
            if (f.getInitializer() != null && f.getModifiers().contains(Modifier.STATIC)) {
                hasStaticInit = true;
                break;
            }
        }
        if (!hasStaticInit) return null;

        Set<Modifier> staticMods = EnumSet.of(Modifier.STATIC);
        MirFunction clinit = new MirFunction("<clinit>", MirType.ofVoid(),
                Collections.emptyList(), staticMods);
        MirBuilder builder = new MirBuilder(clinit);
        SourceLocation loc = hirClass.getLocation();

        for (HirField f : hirClass.getFields()) {
            if (f.getInitializer() != null && f.getModifiers().contains(Modifier.STATIC)) {
                int initVal = lowerExpr(f.getInitializer(), builder);
                builder.emitSetStatic(className, f.getName(),
                        MethodDescriptor.OBJECT_DESC, initVal, loc);
            }
        }
        builder.emitReturnVoid(loc);
        return clinit;
    }

    // ========== 节点降级 ==========

    /**
     * 降级一个 HIR 节点（语句或表达式），返回结果局部变量索引（-1 表示无结果）。
     */
    private int lowerNode(AstNode node, MirBuilder builder) {
        if (node instanceof Block) return lowerBlock((Block) node, builder);
        if (node instanceof ExpressionStmt) return lowerExprStmt((ExpressionStmt) node, builder);
        if (node instanceof HirDeclStmt) return lowerDeclStmt((HirDeclStmt) node, builder);
        if (node instanceof IfStmt) return lowerIf((IfStmt) node, builder);
        if (node instanceof HirLoop) return lowerLoop((HirLoop) node, builder);
        if (node instanceof ForStmt) return lowerFor((ForStmt) node, builder);
        if (node instanceof CStyleForStmt) return lowerCStyleFor((CStyleForStmt) node, builder);
        if (node instanceof HirTry) return lowerTry((HirTry) node, builder);
        if (node instanceof ReturnStmt) return lowerReturn((ReturnStmt) node, builder);
        if (node instanceof ThrowStmt) return lowerThrow((ThrowStmt) node, builder);
        if (node instanceof BreakStmt) return lowerBreakContinue(true, ((BreakStmt) node).getLabel(), node.getLocation(), builder);
        if (node instanceof ContinueStmt) return lowerBreakContinue(false, ((ContinueStmt) node).getLabel(), node.getLocation(), builder);
        if (node instanceof Expression) return lowerExpr((Expression) node, builder);
        return -1;
    }

    private int lowerBlock(Block block, MirBuilder builder) {
        boolean scoped = !block.isTransparent();
        if (scoped) {
            pushLocalScope(builder);
        }
        try {
            int last = -1;
            for (Statement stmt : block.getStatements()) {
                last = lowerNode(stmt, builder);
            }
            return last;
        } finally {
            if (scoped) {
                popLocalScope(builder);
            }
        }
    }

    private int lowerExprStmt(ExpressionStmt stmt, MirBuilder builder) {
        return lowerExpr(stmt.getExpression(), builder);
    }

    private int lowerDeclStmt(HirDeclStmt stmt, MirBuilder builder) {
        HirDecl decl = stmt.getDeclaration();
        if (decl instanceof HirClass) {
            return -1; // 已提升到顶层处理
        }
        if (decl instanceof HirTypeAlias) {
            typeAliasMap.put(((HirTypeAlias) decl).getName(), ((HirTypeAlias) decl).getTargetType());
            return -1;
        }
        if (decl instanceof HirField) {
            HirField field = (HirField) decl;
            if (field.hasInitializer()) {
                int value = lowerExpr(field.getInitializer(), builder);
                MirType localType = hirTypeToMir(field.getType());
                // 如果声明类型是泛型 Object，使用初始化值的更具体类型
                if (value >= 0 && localType.getKind() == MirType.Kind.OBJECT
                        && "java/lang/Object".equals(localType.getClassName())) {
                    List<MirLocal> locals = builder.getFunction().getLocals();
                    if (value < locals.size()) {
                        MirType valueType = locals.get(value).getType();
                        // 允许提升到原始类型（INT/LONG/DOUBLE/FLOAT/BOOLEAN）或更具体的对象类型
                        if (valueType.getKind() == MirType.Kind.INT
                                || valueType.getKind() == MirType.Kind.LONG
                                || valueType.getKind() == MirType.Kind.DOUBLE
                                || valueType.getKind() == MirType.Kind.FLOAT
                                || valueType.getKind() == MirType.Kind.BOOLEAN
                                || (valueType.getKind() == MirType.Kind.OBJECT
                                    && valueType.getClassName() != null
                                    && !"java/lang/Object".equals(valueType.getClassName()))) {
                            localType = valueType;
                        }
                    }
                }
                int local = builder.newLocal(field.getName(), localType);
                bindLocal(builder, field.getName(), local);
                if (field.getType() instanceof FunctionType || field.getInitializer() instanceof HirLambda) {
                    markScopeCallableLocal(builder, local);
                }
                // 直接将初始化值 MOVE 到命名的局部变量
                builder.emitMoveTo(value, local, field.getLocation());
                // lazy 变量：val x by lazy { expr } → 内联懒加载
                if (field.isLazy()) {
                    // 创建辅助 locals: lambda 存储 + 缓存值 + 初始化标记
                    int cacheLocal = builder.newLocal(field.getName() + "$cache",
                            MirType.ofObject("java/lang/Object"));
                    builder.emitMoveTo(builder.emitConstNull(field.getLocation()), cacheLocal, field.getLocation());
                    int doneLocal = builder.newLocal(field.getName() + "$done", MirType.ofBoolean());
                    builder.emitMoveTo(builder.emitConstBool(false, field.getLocation()), doneLocal, field.getLocation());
                    lazyVarLocals.put(field.getName(), new int[]{local, cacheLocal, doneLocal});
                }
                // javaClass() 常量传播：val X = javaClass("literal") → 记录绑定
                if (field.isVal()) {
                    String jcClassName = extractJavaClassName(field.getInitializer());
                    if (jcClassName != null) {
                        javaClassBindings.put(field.getName(), jcClassName.replace('.', '/'));
                    }
                }
                // 顶层变量 → $Module 静态字段（PUTSTATIC 初始化）
                // 块作用域内（while/if/for/try）的变量仅通过寄存器访问，跳过静态字段注册
                if (scriptMode && blockScopeDepth == 0
                        && "main".equals(builder.getFunction().getName())) {
                    topLevelFieldNames.put(field.getName(), field.isVal());
                    if (!field.isVal()) {
                        scopeState(builder).topLevelVarLocalIndices.add(local);
                    }
                    if (field.getType() != null) {
                        topLevelFieldTypes.put(field.getName(), field.getType());
                    }
                    builder.emitPutStatic(moduleClassName, field.getName(),
                            "Ljava/lang/Object;", local, field.getLocation());
                    // 同步到 NovaScriptContext（REPL 跨 eval 共享 + JSR-223 兼容）
                    int nameConst = builder.emitConstString(field.getName(), field.getLocation());
                    String defineOp = field.isVal() ? "defineVal" : "defineVar";
                    builder.emitInvokeStatic(
                            scriptContextOwner() + "|" + defineOp + "|(Ljava/lang/String;Ljava/lang/Object;)V",
                            new int[]{nameConst, local},
                            MirType.ofVoid(), field.getLocation());
                }
                return local;
            }
            int local = builder.newLocal(field.getName(), hirTypeToMir(field.getType()));
            bindLocal(builder, field.getName(), local);
            return local;
        }
        if (decl instanceof HirFunction) {
            // 局部函数 → 编译为 lambda 类并存储到命名局部变量
            HirFunction func = (HirFunction) decl;
            localFunctionDecls.put(func.getName(), func);
            // 检查是否自引用（递归嵌套函数）：预分配局部变量以便捕获分析能找到它
            Set<String> bodyRefs = new LinkedHashSet<>();
            collectVarRefs(func.getBody(), bodyRefs);
            boolean isSelfRecursive = bodyRefs.contains(func.getName());
            int preLocal = -1;
            if (isSelfRecursive) {
                preLocal = builder.newLocal(func.getName(), MirType.ofObject("java/lang/Object"));
                bindLocal(builder, func.getName(), preLocal);
            }
            HirLambda lambda = new HirLambda(func.getLocation(), null,
                    func.getParams(), func.getBody(), Collections.emptyList());
            int lambdaInst = lowerLambda(lambda, builder);
            if (preLocal >= 0) {
                markScopeCallableLocal(builder, preLocal);
                // 自引用：赋值到预分配的 local，并回填捕获字段
                builder.emitMoveTo(lambdaInst, preLocal, func.getLocation());
                builder.emitSetField(lambdaInst, func.getName(), preLocal, func.getLocation());
                return preLocal;
            }
            MirType lambdaType = builder.getFunction().getLocals().get(lambdaInst).getType();
            int local = builder.newLocal(func.getName(), lambdaType);
            bindLocal(builder, func.getName(), local);
            markScopeCallableLocal(builder, local);
            builder.emitMoveTo(lambdaInst, local, func.getLocation());
            return local;
        }
        return -1;
    }

    /**
     * if → Branch(cond, B_then, B_else) + merge
     */
    private int lowerIf(IfStmt node, MirBuilder builder) {
        SourceLocation loc = node.getLocation();
        int cond = lowerExpr(node.getCondition(), builder);

        BasicBlock thenBlock = builder.newBlock();
        BasicBlock elseBlock = node.hasElse() ? builder.newBlock() : null;
        BasicBlock mergeBlock = builder.newBlock();

        // 预分配结果变量（初始 null，用于合并分支值）
        // 无 else 时也分配：WhenStmt 降级为嵌套 IfStmt 链，需逐层传递结果
        int resultLocal = builder.emitConstNull(loc);

        builder.emitBranch(cond, thenBlock.getId(),
                elseBlock != null ? elseBlock.getId() : mergeBlock.getId(), loc);

        // then
        builder.switchToBlock(thenBlock);
        blockScopeDepth++;
        pushLocalScope(builder);
        int thenVal;
        try {
            thenVal = lowerNode(node.getThenBranch(), builder);
        } finally {
            popLocalScope(builder);
            blockScopeDepth--;
        }
        if (thenVal >= 0 && resultLocal >= 0 && !builder.getCurrentBlock().hasTerminator()) {
            builder.emitMoveTo(thenVal, resultLocal, loc);
        }
        if (!builder.getCurrentBlock().hasTerminator()) {
            builder.emitGoto(mergeBlock.getId(), loc);
        }

        // else
        int elseVal = -1;
        if (node.hasElse()) {
            builder.switchToBlock(elseBlock);
            blockScopeDepth++;
            pushLocalScope(builder);
            try {
                elseVal = lowerNode(node.getElseBranch(), builder);
            } finally {
                popLocalScope(builder);
                blockScopeDepth--;
            }
            if (elseVal >= 0 && resultLocal >= 0 && !builder.getCurrentBlock().hasTerminator()) {
                builder.emitMoveTo(elseVal, resultLocal, loc);
            }
            if (!builder.getCurrentBlock().hasTerminator()) {
                builder.emitGoto(mergeBlock.getId(), loc);
            }
        }

        builder.switchToBlock(mergeBlock);
        return resultLocal;
    }

    /**
     * 条件表达式 → Branch + 两分支写入同一结果变量 + merge。
     * 替代 Phi 节点：两个分支将结果 MOVE 到共享的结果局部变量。
     */
    private int lowerConditional(ConditionalExpr node, MirBuilder builder) {
        // 尝试优化为 Switch（枚举/常量 when 链）
        int switchResult = trySwitchOptimization(node, builder);
        if (switchResult >= 0) return switchResult;

        SourceLocation loc = node.getLocation();
        int cond = lowerExpr(node.getCondition(), builder);

        // 预分配并初始化结果局部变量（确保 JVM 验证器在所有路径上都能看到已初始化的 local）
        int resultLocal = builder.emitConstNull(loc);

        BasicBlock thenBlock = builder.newBlock();
        BasicBlock elseBlock = builder.newBlock();
        BasicBlock mergeBlock = builder.newBlock();

        builder.emitBranch(cond, thenBlock.getId(), elseBlock.getId(), loc);

        // then 分支：计算结果并写入 resultLocal
        builder.switchToBlock(thenBlock);
        pushLocalScope(builder);
        int thenVal;
        try {
            thenVal = lowerExpr(node.getThenExpr(), builder);
        } finally {
            popLocalScope(builder);
        }
        if (thenVal >= 0) {
            builder.emitMoveTo(thenVal, resultLocal, loc);
        }
        if (!builder.getCurrentBlock().hasTerminator()) {
            builder.emitGoto(mergeBlock.getId(), loc);
        }

        // else 分支：计算结果并写入 resultLocal
        builder.switchToBlock(elseBlock);
        pushLocalScope(builder);
        int elseVal;
        try {
            elseVal = lowerExpr(node.getElseExpr(), builder);
        } finally {
            popLocalScope(builder);
        }
        if (elseVal >= 0) {
            builder.emitMoveTo(elseVal, resultLocal, loc);
        }
        if (!builder.getCurrentBlock().hasTerminator()) {
            builder.emitGoto(mergeBlock.getId(), loc);
        }

        builder.switchToBlock(mergeBlock);
        return resultLocal;
    }

    /**
     * 尝试将 ConditionalExpr 链优化为 MirTerminator.Switch。
     * 检测模式: 嵌套 if-else 链，每个条件是 subject == constant_key（枚举/int/string）。
     * @return 结果局部变量索引，不匹配时返回 -1
     */
    private int trySwitchOptimization(ConditionalExpr node, MirBuilder builder) {
        List<Object[]> switchCases = new ArrayList<>(); // [caseKey, thenExpr]
        Expression subject = null;
        Expression current = node;

        while (current instanceof ConditionalExpr) {
            ConditionalExpr ce = (ConditionalExpr) current;
            List<Object> keys = new ArrayList<>();
            Expression detectedSubject = extractEqKeys(ce.getCondition(), keys);
            if (detectedSubject == null || keys.isEmpty()) break;

            if (subject == null) subject = detectedSubject;
            else if (subject != detectedSubject) break; // 不同 subject 引用，放弃

            // guard 条件会产生嵌套 ConditionalExpr 作为 thenExpr，此时不能优化为 switch
            if (ce.getThenExpr() instanceof ConditionalExpr) break;

            for (Object key : keys) {
                switchCases.add(new Object[]{key, ce.getThenExpr()});
            }
            current = ce.getElseExpr();
        }

        if (switchCases.size() >= 2) {
            return lowerAsSwitch(subject, switchCases, current, builder, node.getLocation());
        }
        return -1;
    }

    /**
     * 从条件表达式提取 EQ 比较的 keys。处理单个 EQ 和 OR 组合。
     * @return subject 表达式引用，不匹配返回 null
     */
    private Expression extractEqKeys(Expression cond, List<Object> keys) {
        if (!(cond instanceof BinaryExpr)) return null;
        BinaryExpr bin = (BinaryExpr) cond;

        if (bin.getOperator() == BinaryExpr.BinaryOp.EQ) {
            Object key = extractConstantKey(bin.getRight());
            if (key == null) return null;
            keys.add(key);
            return bin.getLeft();
        }

        if (bin.getOperator() == BinaryExpr.BinaryOp.OR) {
            Expression leftSubject = extractEqKeys(bin.getLeft(), keys);
            if (leftSubject == null) return null;
            Expression rightSubject = extractEqKeys(bin.getRight(), keys);
            if (rightSubject == null || leftSubject != rightSubject) return null;
            return leftSubject;
        }

        return null;
    }

    /**
     * 提取编译期常量 key（枚举条目名/int/string 字面量）。
     */
    private Object extractConstantKey(Expression expr) {
        if (expr instanceof MemberExpr) {
            MemberExpr fa = (MemberExpr) expr;
            if (fa.getTarget() instanceof Identifier) {
                String cls = ((Identifier) fa.getTarget()).getName();
                String internalName = resolveKnownNovaClassInternalName(cls);
                if (internalName != null && enumClassNames.contains(internalName)) {
                    return fa.getMember();
                }
            }
        }
        if (expr instanceof Literal) {
            Literal lit = (Literal) expr;
            if (lit.getKind() == LiteralKind.INT) return lit.getValue();
            if (lit.getKind() == LiteralKind.STRING) return lit.getValue();
        }
        return null;
    }

    /**
     * 生成 Switch MIR：subject 求值一次，各 case 走 HashMap O(1) 查找。
     */
    private int lowerAsSwitch(Expression subject, List<Object[]> cases,
                              Expression elseExpr, MirBuilder builder, SourceLocation loc) {
        int subjectLocal = lowerExpr(subject, builder);
        int resultLocal = builder.emitConstNull(loc);

        BasicBlock defaultBlock = builder.newBlock();
        BasicBlock mergeBlock = builder.newBlock();
        Map<Object, Integer> caseMap = new LinkedHashMap<>();

        // 同一 thenExpr 引用的多个 key 共享同一块（处理 1, 2 -> body 场景）
        IdentityHashMap<Expression, BasicBlock> exprBlocks = new IdentityHashMap<>();
        List<Expression> orderedExprs = new ArrayList<>();

        for (Object[] c : cases) {
            Expression thenExpr = (Expression) c[1];
            BasicBlock block = exprBlocks.get(thenExpr);
            if (block == null) {
                block = builder.newBlock();
                exprBlocks.put(thenExpr, block);
                orderedExprs.add(thenExpr);
            }
            caseMap.put(c[0], block.getId());
        }

        builder.emitSwitch(subjectLocal, caseMap, defaultBlock.getId(), loc);

        for (Expression thenExpr : orderedExprs) {
            builder.switchToBlock(exprBlocks.get(thenExpr));
            pushLocalScope(builder);
            int val;
            try {
                val = lowerExpr(thenExpr, builder);
            } finally {
                popLocalScope(builder);
            }
            if (val >= 0) builder.emitMoveTo(val, resultLocal, loc);
            if (!builder.getCurrentBlock().hasTerminator()) builder.emitGoto(mergeBlock.getId(), loc);
        }

        builder.switchToBlock(defaultBlock);
        pushLocalScope(builder);
        int elseVal;
        try {
            elseVal = lowerExpr(elseExpr, builder);
        } finally {
            popLocalScope(builder);
        }
        if (elseVal >= 0) builder.emitMoveTo(elseVal, resultLocal, loc);
        if (!builder.getCurrentBlock().hasTerminator()) builder.emitGoto(mergeBlock.getId(), loc);

        builder.switchToBlock(mergeBlock);
        return resultLocal;
    }

    /**
     * while/do-while → header, body, exit blocks
     */
    private int lowerLoop(HirLoop node, MirBuilder builder) {
        SourceLocation loc = node.getLocation();

        BasicBlock headerBlock = builder.newBlock();
        BasicBlock bodyBlock = builder.newBlock();
        BasicBlock exitBlock = builder.newBlock();

        loopStack.push(new LoopContext(node.getLabel(), headerBlock.getId(), exitBlock.getId()));
        blockScopeDepth++;
        pushLocalScope(builder);
        try {
            if (node.isDoWhile()) {
                // do-while: 先执行 body
                builder.emitGoto(bodyBlock.getId(), loc);

                builder.switchToBlock(bodyBlock);
                lowerNode(node.getBody(), builder);
                if (!builder.getCurrentBlock().hasTerminator()) {
                    builder.emitGoto(headerBlock.getId(), loc);
                }

                builder.switchToBlock(headerBlock);
                int cond = lowerExpr(node.getCondition(), builder);
                builder.emitBranch(cond, bodyBlock.getId(), exitBlock.getId(), loc);
            } else {
                // while: 先检查条件
                builder.emitGoto(headerBlock.getId(), loc);

                builder.switchToBlock(headerBlock);
                int cond = lowerExpr(node.getCondition(), builder);
                builder.emitBranch(cond, bodyBlock.getId(), exitBlock.getId(), loc);

                builder.switchToBlock(bodyBlock);
                lowerNode(node.getBody(), builder);
                if (!builder.getCurrentBlock().hasTerminator()) {
                    builder.emitGoto(headerBlock.getId(), loc);
                }
            }
        } finally {
            popLocalScope(builder);
            blockScopeDepth--;
            loopStack.pop();
        }

        builder.switchToBlock(exitBlock);
        return -1;
    }

    /**
     * for → 展开为 iterator 模式或计数器循环
     */
    private int lowerFor(ForStmt node, MirBuilder builder) {
        SourceLocation loc = node.getLocation();

        // 特殊处理：for (i in start..end) → 计数器循环
        if (node.getIterable() instanceof RangeExpr) {
            return lowerForRange(node, (RangeExpr) node.getIterable(), builder);
        }

        // 通用路径：NovaCollections.toIterable() 桥接 + Iterator 接口
        int iterable = lowerExpr(node.getIterable(), builder);
        int iterableObj = builder.emitInvokeStatic(
                "com/novalang/runtime/NovaCollections|toIterable|(Ljava/lang/Object;)Ljava/lang/Iterable;",
                new int[]{iterable}, MirType.ofObject("java/lang/Iterable"), loc);
        int iter = builder.emitInvokeInterfaceDesc(iterableObj, "iterator", new int[0],
                "java/lang/Iterable", "()Ljava/util/Iterator;",
                MirType.ofObject("java/util/Iterator"), loc);

        BasicBlock headerBlock = builder.newBlock();
        BasicBlock bodyBlock = builder.newBlock();
        BasicBlock exitBlock = builder.newBlock();

        builder.emitGoto(headerBlock.getId(), loc);

        // header: hasNext() check
        builder.switchToBlock(headerBlock);
        int hasNext = builder.emitInvokeInterfaceDesc(iter, "hasNext", new int[0],
                "java/util/Iterator", "()Z",
                MirType.ofBoolean(), loc);
        builder.emitBranch(hasNext, bodyBlock.getId(), exitBlock.getId(), loc);

        // body: next() + loop body
        builder.switchToBlock(bodyBlock);
        int next = builder.emitInvokeInterfaceDesc(iter, "next", new int[0],
                "java/util/Iterator", "()Ljava/lang/Object;",
                MirType.ofObject("java/lang/Object"), loc);

        // 绑定循环变量（置于独立的循环词法作用域内，避免循环变量泄漏到后续语句）
        pushLocalScope(builder);
        try {
            List<DestructuringEntry> entries = node.getEntries();
            if (entries.size() == 1 && !entries.get(0).isNameBased()) {
                String varName = entries.get(0).getLocalName();
                if (varName != null) {
                    int varLocal = builder.newLocal(varName, MirType.ofObject("java/lang/Object"));
                    bindLocal(builder, varName, varLocal);
                    builder.emitMoveTo(next, varLocal, loc);
                }
            } else {
                // 解构：支持位置和名称解构
                for (int vi = 0; vi < entries.size(); vi++) {
                    DestructuringEntry entry = entries.get(vi);
                    if (entry.isSkip()) continue;
                    String varName = entry.getLocalName();
                    if (varName == null) continue;

                    int value;
                    if (entry.isNameBased()) {
                        // 名称解构: NovaDynamic.getMember(next, propertyName)
                        // 使用动态成员访问（编译模式下 next 类型为 Object，无法用 GETFIELD）
                        int nameConst = builder.emitConstString(entry.getPropertyName(), loc);
                        value = builder.emitInvokeStatic(
                                "com/novalang/runtime/NovaDynamic|getMember|(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;",
                                new int[]{next, nameConst}, MirType.ofObject("java/lang/Object"), loc);
                    } else {
                        // 位置解构: componentN(next, vi+1)
                        int nConst = builder.emitConstInt(vi + 1, loc);
                        value = builder.emitInvokeStatic(
                                "com/novalang/runtime/NovaCollections|componentN|(Ljava/lang/Object;I)Ljava/lang/Object;",
                                new int[]{next, nConst}, MirType.ofObject("java/lang/Object"), loc);
                    }
                    int varLocal = builder.newLocal(varName, MirType.ofObject("java/lang/Object"));
                    bindLocal(builder, varName, varLocal);
                    builder.emitMoveTo(value, varLocal, loc);
                }
            }

            loopStack.push(new LoopContext(node.getLabel(), headerBlock.getId(), exitBlock.getId()));
            blockScopeDepth++;
            try {
                lowerNode(node.getBody(), builder);
            } finally {
                blockScopeDepth--;
                loopStack.pop();
            }
        } finally {
            popLocalScope(builder);
        }
        if (!builder.getCurrentBlock().hasTerminator()) {
            builder.emitGoto(headerBlock.getId(), loc);
        }

        builder.switchToBlock(exitBlock);
        return -1;
    }

    /**
     * for (i in start..end) → 计数器循环（无需 iterator）
     */
    private int lowerForRange(ForStmt node, RangeExpr range, MirBuilder builder) {
        SourceLocation loc = node.getLocation();

        // 计算 start 和 end
        int start = lowerExpr(range.getStart(), builder);
        int end = lowerExpr(range.getEnd(), builder);

        // 创建循环变量（INT 类型，避免装箱开销；置于独立词法作用域）
        pushLocalScope(builder);
        try {
            String varName = node.getEntries().get(0).getLocalName();
            int loopVar = builder.newLocal(varName, MirType.ofInt());
            bindLocal(builder, varName, loopVar);
            builder.emitMoveTo(start, loopVar, loc);

            BasicBlock headerBlock = builder.newBlock();
            BasicBlock bodyBlock = builder.newBlock();
            BasicBlock exitBlock = builder.newBlock();

            builder.emitGoto(headerBlock.getId(), loc);

            // header: check loopVar <= end (inclusive) 或 < end (exclusive)
            builder.switchToBlock(headerBlock);
            BinaryOp cmpOp = range.isEndExclusive() ? BinaryOp.LT : BinaryOp.LE;
            int cond = builder.emitBinary(cmpOp, loopVar, end, MirType.ofBoolean(), loc);
            builder.emitBranch(cond, bodyBlock.getId(), exitBlock.getId(), loc);

            // body
            builder.switchToBlock(bodyBlock);

            // continue 应跳转到递增+header，而非直接跳 header（否则跳过 i++）
            BasicBlock incrBlock = builder.newBlock();
            loopStack.push(new LoopContext(node.getLabel(), incrBlock.getId(), exitBlock.getId()));
            blockScopeDepth++;
            try {
                lowerNode(node.getBody(), builder);
            } finally {
                blockScopeDepth--;
                loopStack.pop();
            }

            if (!builder.getCurrentBlock().hasTerminator()) {
                builder.emitGoto(incrBlock.getId(), loc);
            }

            // 递增循环变量（支持 step）
            builder.switchToBlock(incrBlock);
            int stepVal;
            if (range.hasStep()) {
                stepVal = lowerExpr(range.getStep(), builder);
            } else {
                stepVal = builder.emitConstInt(1, loc);
            }
            int incremented = builder.emitBinary(BinaryOp.ADD, loopVar, stepVal, MirType.ofInt(), loc);
            builder.emitMoveTo(incremented, loopVar, loc);
            builder.emitGoto(headerBlock.getId(), loc);

            builder.switchToBlock(exitBlock);
        } finally {
            popLocalScope(builder);
        }
        return -1;
    }

    /**
     * C 风格 for: for (var i = 0; i < n; i += 1) { ... }
     */
    private int lowerCStyleFor(CStyleForStmt node, MirBuilder builder) {
        SourceLocation loc = node.getLocation();

        // init: 声明循环变量并赋初值（置于独立词法作用域）
        int initVal = lowerExpr(node.getInit(), builder);
        pushLocalScope(builder);
        try {
            int loopVar = builder.newLocal(node.getVarName(), MirType.ofObject("java/lang/Object"));
            bindLocal(builder, node.getVarName(), loopVar);
            builder.emitMoveTo(initVal, loopVar, loc);

            BasicBlock headerBlock = builder.newBlock();
            BasicBlock bodyBlock = builder.newBlock();
            BasicBlock incrBlock = builder.newBlock();
            BasicBlock exitBlock = builder.newBlock();

            builder.emitGoto(headerBlock.getId(), loc);

            // header: condition check
            builder.switchToBlock(headerBlock);
            if (node.getCondition() != null) {
                int cond = lowerExpr(node.getCondition(), builder);
                builder.emitBranch(cond, bodyBlock.getId(), exitBlock.getId(), loc);
            } else {
                builder.emitGoto(bodyBlock.getId(), loc);
            }

            // body
            builder.switchToBlock(bodyBlock);
            loopStack.push(new LoopContext(node.getLabel(), incrBlock.getId(), exitBlock.getId()));
            blockScopeDepth++;
            try {
                lowerNode(node.getBody(), builder);
            } finally {
                blockScopeDepth--;
                loopStack.pop();
            }
            if (!builder.getCurrentBlock().hasTerminator()) {
                builder.emitGoto(incrBlock.getId(), loc);
            }

            // incr: update expression
            builder.switchToBlock(incrBlock);
            if (node.getUpdate() != null) {
                lowerExpr(node.getUpdate(), builder);
            }
            builder.emitGoto(headerBlock.getId(), loc);

            builder.switchToBlock(exitBlock);
        } finally {
            popLocalScope(builder);
        }
        return -1;
    }

    /**
     * try-catch-finally
     */
    private int lowerTry(HirTry node, MirBuilder builder) {
        SourceLocation loc = node.getLocation();

        // 预分配结果局部变量并初始化为 null（确保 JVM 验证器在所有路径上都能看到已初始化的 local）
        int resultLocal = builder.emitConstNull(loc);

        // try 开始块
        BasicBlock tryStartBlock = builder.newBlock();
        builder.emitGoto(tryStartBlock.getId(), loc);
        builder.switchToBlock(tryStartBlock);

        // 如有 finally，入栈上下文（lowerReturn/lowerThrow 会内联 finally）
        if (node.hasFinally()) {
            finallyStack.push(node.getFinallyBlock());
        }

        // 降级 try 体
        blockScopeDepth++;
        pushLocalScope(builder);
        int tryResult;
        try {
            tryResult = lowerNode(node.getTryBlock(), builder);
        } finally {
            popLocalScope(builder);
            blockScopeDepth--;
        }

        // merge 块（同时也是 try 的 end 标记）
        BasicBlock mergeBlock = builder.newBlock();
        if (!builder.getCurrentBlock().hasTerminator()) {
            if (tryResult >= 0) {
                builder.emitMoveTo(tryResult, resultLocal, loc);
            }
            builder.emitGoto(mergeBlock.getId(), loc);
        }

        // 降级每个 catch 子句
        BasicBlock firstCatchBlock = null;
        for (HirTry.CatchClause catchClause : node.getCatches()) {
            BasicBlock catchBlock = builder.newBlock();
            if (firstCatchBlock == null) firstCatchBlock = catchBlock;
            builder.switchToBlock(catchBlock);

            // 异常参数 local（MirCodeGenerator 在 handler 入口 ASTORE 栈顶异常）
            int exLocal;
            int catchResult;
            pushLocalScope(builder);
            try {
                exLocal = builder.newLocal(catchClause.getParamName(),
                        MirType.ofObject("java/lang/Exception"));
                bindLocal(builder, catchClause.getParamName(), exLocal);

                // 降级 catch 体
                blockScopeDepth++;
                try {
                    catchResult = lowerNode(catchClause.getBody(), builder);
                } finally {
                    blockScopeDepth--;
                }
            } finally {
                popLocalScope(builder);
            }

            // 密封 catch 参数作用域：重命名 catch 局部变量，防止在 catch 外部被名称查找误匹配
            List<MirLocal> allLocals = builder.getFunction().getLocals();
            if (exLocal < allLocals.size()) {
                MirLocal catchLocal = allLocals.get(exLocal);
                if (catchLocal.getName().equals(catchClause.getParamName())) {
                    catchLocal.setName("$catch$" + catchLocal.getName());
                }
            }

            if (!builder.getCurrentBlock().hasTerminator()) {
                if (catchResult >= 0) {
                    builder.emitMoveTo(catchResult, resultLocal, loc);
                }
                builder.emitGoto(mergeBlock.getId(), loc);
            }

            // 注册异常表（未指定异常类型时默认捕获 Exception）
            String exType = catchClause.getExceptionType() != null
                    ? typeToInternalName(catchClause.getExceptionType())
                    : "java/lang/Exception";
            builder.getFunction().addTryCatchEntry(
                    tryStartBlock.getId(), mergeBlock.getId(),
                    catchBlock.getId(), exType, exLocal);
            // 多异常捕获: 为备选类型注册额外的异常表条目（指向同一 handler block）
            if (catchClause.isMultiCatch()) {
                for (HirType extraType : catchClause.getExtraExceptionTypes()) {
                    String extraExType = typeToInternalName(extraType);
                    builder.getFunction().addTryCatchEntry(
                            tryStartBlock.getId(), mergeBlock.getId(),
                            catchBlock.getId(), extraExType, exLocal);
                }
            }
        }

        // catch 区域结束标记块（供 finally catch-all 覆盖 catch 体内的隐式异常）
        BasicBlock catchRegionEnd = null;
        if (node.hasFinally() && firstCatchBlock != null) {
            catchRegionEnd = builder.newBlock();
        }

        // 出栈 finally 上下文
        if (node.hasFinally()) {
            finallyStack.pop();
        }

        // 正常路径：mergeBlock 中执行 finally
        builder.switchToBlock(mergeBlock);
        if (node.hasFinally()) {
            blockScopeDepth++;
            lowerNode(node.getFinallyBlock(), builder);
            blockScopeDepth--;
        }

        // 异常路径 catch-all：未被具体 catch 子句捕获的异常也须执行 finally
        if (node.hasFinally()) {
            // 正常路径需跳过异常处理块到 continuation
            BasicBlock afterFinally = builder.newBlock();
            if (!builder.getCurrentBlock().hasTerminator()) {
                builder.emitGoto(afterFinally.getId(), loc);
            }

            BasicBlock finallyHandler = builder.newBlock();
            builder.switchToBlock(finallyHandler);
            int excLocal = builder.newLocal("$finallyExc",
                    MirType.ofObject("java/lang/Throwable"));
            blockScopeDepth++;
            lowerNode(node.getFinallyBlock(), builder);
            blockScopeDepth--;
            if (!builder.getCurrentBlock().hasTerminator()) {
                builder.emitThrow(excLocal, loc);
            }
            builder.getFunction().addTryCatchEntry(
                    tryStartBlock.getId(), mergeBlock.getId(),
                    finallyHandler.getId(), null, excLocal);

            // catch 体内抛出的异常也须执行 finally（catch 块在 mergeBlock 之后发射）
            if (catchRegionEnd != null) {
                builder.getFunction().addTryCatchEntry(
                        firstCatchBlock.getId(), catchRegionEnd.getId(),
                        finallyHandler.getId(), null, excLocal);
            }

            // 切回 continuation 块，后续代码在此发射
            builder.switchToBlock(afterFinally);
        }

        return resultLocal;
    }

    private int lowerReturn(ReturnStmt node, MirBuilder builder) {
        if (node.hasValue()) {
            int value = lowerExpr(node.getValue(), builder);
            // 在 return 前执行所有 finally 块（从内到外）
            for (AstNode finallyBlock : finallyStack) {
                lowerNode(finallyBlock, builder);
            }
            builder.emitReturn(value, node.getLocation());
        } else {
            for (AstNode finallyBlock : finallyStack) {
                lowerNode(finallyBlock, builder);
            }
            builder.emitReturnVoid(node.getLocation());
        }
        return -1;
    }

    private int lowerThrow(ThrowStmt node, MirBuilder builder) {
        int exc = lowerExpr(node.getException(), builder);
        // 不在此处内联 finally 块 — 依赖 TryCatchEntry 异常处理表来执行 finally
        // （lowerReturn 保留 finally 内联，因为 return 不触发异常处理表）
        // JVM athrow 要求 Throwable；Nova 允许 throw 任意值，包装为 RuntimeException
        SourceLocation loc = node.getLocation();
        int msg = builder.emitInvokeVirtualDesc(exc, "toString", new int[]{},
                "java/lang/Object", "()Ljava/lang/String;",
                MirType.ofObject("java/lang/String"), loc);
        int wrapped = builder.emitNewObject("java/lang/RuntimeException",
                new int[]{msg}, loc);
        builder.emitThrow(wrapped, loc);
        return -1;
    }

    private int lowerBreakContinue(boolean isBreak, String label, SourceLocation location, MirBuilder builder) {
        LoopContext target = null;
        if (label != null) {
            // 标签跳转：查找匹配 label 的循环
            for (LoopContext ctx : loopStack) {
                if (label.equals(ctx.label)) {
                    target = ctx;
                    break;
                }
            }
        } else if (!loopStack.isEmpty()) {
            // 无标签：最内层循环
            target = loopStack.peek();
        }
        if (target == null) {
            // lambda 内部的 break/continue：生成 throw LoopSignal（non-local jump）
            String signalField = isBreak ? "BREAK" : "CONTINUE";
            int signal = builder.emitGetStatic("com/novalang/runtime/LoopSignal", signalField,
                    "Lcom/novalang/runtime/LoopSignal;",
                    MirType.ofObject("com/novalang/runtime/LoopSignal"), location);
            builder.emitThrow(signal, location);
            return -1;
        }
        int blockId = isBreak ? target.exitBlockId : target.headerBlockId;
        builder.emitGoto(blockId, location);
        return -1;
    }

    /**
     * 错误传播操作符 `?`：
     * result? → if (result.isErr()) return result; else result.getValue()
     */
    private int lowerErrorPropagation(ErrorPropagationExpr expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();
        int operand = lowerExpr(expr.getOperand(), builder);

        // 预分配结果 local
        int resultLocal = builder.emitConstNull(loc);

        // 1. null 检查: operand == null → return null
        int nullConst = builder.emitConstNull(loc);
        int isNull = builder.emitBinary(BinaryOp.EQ, operand, nullConst,
                MirType.ofBoolean(), loc);
        BasicBlock nullReturnBlock = builder.newBlock();
        BasicBlock notNullBlock = builder.newBlock();
        builder.emitBranch(isNull, nullReturnBlock.getId(), notNullBlock.getId(), loc);

        builder.switchToBlock(nullReturnBlock);
        builder.emitReturn(nullConst, loc);

        // 2. Result 检查: operand is NovaResult
        builder.switchToBlock(notNullBlock);
        int isResult = builder.emitTypeCheck(operand, "com/novalang/runtime/NovaResult", loc);
        BasicBlock resultBlock = builder.newBlock();
        BasicBlock passBlock = builder.newBlock();
        builder.emitBranch(isResult, resultBlock.getId(), passBlock.getId(), loc);

        // Result 分支: isErr → return Err, else getValue()
        builder.switchToBlock(resultBlock);
        int isErr = builder.emitInvokeVirtualDesc(operand, "isErr", new int[0],
                "com/novalang/runtime/NovaResult", "()Z",
                MirType.ofBoolean(), loc);
        BasicBlock errBlock = builder.newBlock();
        BasicBlock okBlock = builder.newBlock();
        builder.emitBranch(isErr, errBlock.getId(), okBlock.getId(), loc);

        builder.switchToBlock(errBlock);
        builder.emitReturn(operand, loc);

        builder.switchToBlock(okBlock);
        int value = builder.emitInvokeVirtualDesc(operand, "getValue", new int[0],
                "com/novalang/runtime/NovaResult", "()Ljava/lang/Object;",
                MirType.ofObject("java/lang/Object"), loc);
        builder.emitMoveTo(value, resultLocal, loc);
        BasicBlock mergeBlock = builder.newBlock();
        builder.emitGoto(mergeBlock.getId(), loc);

        // 非 Result 分支: 直接使用 operand
        builder.switchToBlock(passBlock);
        builder.emitMoveTo(operand, resultLocal, loc);
        builder.emitGoto(mergeBlock.getId(), loc);

        builder.switchToBlock(mergeBlock);

        return resultLocal;
    }

    // ========== 表达式降级 ==========

    private int lowerExpr(Expression expr, MirBuilder builder) {
        if (expr == null) return -1;
        boolean profileTop = NovaCompileProfile.enabled() && expressionProfileDepth == 0;
        long profileStart = profileTop ? NovaCompileProfile.start() : 0L;
        expressionProfileDepth++;
        try {
            return lowerExprImpl(expr, builder);
        } finally {
            expressionProfileDepth--;
            if (profileTop) {
                NovaCompileProfile.add("hir-to-mir.expr." + expr.getClass().getSimpleName(), profileStart);
            }
        }
    }

    private int lowerExprImpl(Expression expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();

        if (expr instanceof Literal) return lowerLiteral((Literal) expr, builder);
        if (expr instanceof Identifier) {
            Identifier identifier = (Identifier) expr;
            String javaInternalName = javaImports.get(identifier.getName());
            if (javaInternalName != null) {
                if (hasVisibleValueBinding(identifier.getName(), builder)) {
                    return lowerVarRef(identifier, builder);
                }
                return builder.emitConstClass(javaInternalName, loc);
            }
            // object 名称作为值使用时读取单例，不能落入普通变量的 Bindings 查询。
            // 局部变量、参数和接收者字段仍优先，避免单例名称抢占同名值。
            String objectInternalName = resolveKnownNovaClassInternalName(identifier.getName());
            if (objectInternalName != null
                    && objectNames.contains(objectInternalName)
                    && !hasVisibleValueBinding(identifier.getName(), builder)) {
                return builder.emitGetStatic(objectInternalName, "INSTANCE",
                        "L" + objectInternalName + ";", MirType.ofObject(objectInternalName), loc);
            }
            return lowerVarRef(identifier, builder);
        }
        if (expr instanceof BinaryExpr) return lowerBinary((BinaryExpr) expr, builder);
        if (expr instanceof UnaryExpr) return lowerUnary((UnaryExpr) expr, builder);
        if (expr instanceof HirCall) return lowerCall((HirCall) expr, builder);
        if (expr instanceof MemberExpr) return lowerFieldAccess((MemberExpr) expr, builder);
        if (expr instanceof IndexExpr) return lowerIndex((IndexExpr) expr, builder);
        if (expr instanceof AssignExpr) return lowerAssign((AssignExpr) expr, builder);
        if (expr instanceof TypeCheckExpr) return lowerTypeCheck((TypeCheckExpr) expr, builder);
        if (expr instanceof TypeCastExpr) return lowerTypeCast((TypeCastExpr) expr, builder);
        if (expr instanceof HirNew) return lowerNew((HirNew) expr, builder);
        if (expr instanceof ThisExpr) {
            return lowerThisReceiver(expr.getLocation(), builder);
        }
        if (expr instanceof NotNullExpr) {
            int operand = lowerExpr(((NotNullExpr) expr).getOperand(), builder);
            // null 时抛出 NullPointerException
            int nullConst = builder.emitConstNull(expr.getLocation());
            int isNull = builder.emitBinary(BinaryOp.EQ, operand, nullConst,
                    MirType.ofBoolean(), expr.getLocation());
            BasicBlock throwBlock = builder.newBlock();
            BasicBlock passBlock = builder.newBlock();
            builder.emitBranch(isNull, throwBlock.getId(), passBlock.getId(), expr.getLocation());
            builder.switchToBlock(throwBlock);
            int msgConst = builder.emitConstString("Value is null but non-null was asserted", expr.getLocation());
            int npe = builder.emitNewObject("java/lang/NullPointerException", new int[]{msgConst}, expr.getLocation());
            builder.emitThrow(npe, expr.getLocation());
            builder.switchToBlock(passBlock);
            return operand;
        }
        if (expr instanceof AwaitExpr) {
            int future = lowerExpr(((AwaitExpr) expr).getOperand(), builder);
            // await → ConcurrencyHelper.awaitJoin(target)
            // 统一处理 CompletableFuture / CompileJob / NovaJob 等
            String extra = "com/novalang/runtime/stdlib/ConcurrencyHelper|awaitJoin|(Ljava/lang/Object;)Ljava/lang/Object;";
            return builder.emitInvokeStatic(extra, new int[]{future},
                    MirType.ofObject("java/lang/Object"), expr.getLocation());
        }
        if (expr instanceof ConditionalExpr) {
            return lowerConditional((ConditionalExpr) expr, builder);
        }
        if (expr instanceof BlockExpr) {
            BlockExpr blockExpr = (BlockExpr) expr;
            blockScopeDepth++;
            pushLocalScope(builder);
            try {
                for (Statement stmt : blockExpr.getStatements()) {
                    lowerNode(stmt, builder);
                }
                return lowerExpr(blockExpr.getResult(), builder);
            } finally {
                popLocalScope(builder);
                blockScopeDepth--;
            }
        }
        if (expr instanceof RangeExpr) {
            RangeExpr range = (RangeExpr) expr;
            int startVal = lowerExpr(range.getStart(), builder);
            int endVal = lowerExpr(range.getEnd(), builder);
            int inclusive = builder.emitConstBool(!range.isEndExclusive(), loc);
            String extra = "com/novalang/runtime/NovaCollections|createRange|(IIZ)Ljava/util/List;";
            return builder.emitInvokeStatic(extra, new int[]{startVal, endVal, inclusive},
                    MirType.ofObject("java/util/ArrayList"), loc);
        }
        if (expr instanceof HirCollectionLiteral) {
            return lowerCollectionLiteral((HirCollectionLiteral) expr, builder);
        }
        if (expr instanceof HirObjectLiteral) {
            return lowerObjectLiteral((HirObjectLiteral) expr, builder);
        }
        if (expr instanceof HirLambda) {
            return lowerLambda((HirLambda) expr, builder);
        }
        if (expr instanceof ErrorPropagationExpr) {
            return lowerErrorPropagation((ErrorPropagationExpr) expr, builder);
        }
        if (expr instanceof MethodRefExpr) {
            return lowerMethodRef((MethodRefExpr) expr, builder);
        }

        // 其余表达式默认返回 null
        return builder.emitConstNull(loc);
    }

    private int lowerObjectLiteral(HirObjectLiteral expr, MirBuilder builder) {
        String anonName = currentEnclosingClassName + "$" + (++anonymousClassCounter);
        String outerOwner = currentEnclosingClassName;
        if (outerOwner != null && findThisLocal(builder) == null) {
            outerOwner = null;
        }
        if (outerOwner != null) {
            anonymousOuterOwners.put(anonName, outerOwner);
        }

        // 解析 superClass 和 interfaces
        String superClass = "java/lang/Object";
        List<String> interfaces = new ArrayList<>();
        for (HirType st : expr.getSuperTypes()) {
            String resolved = typeToInternalName(st);
            Class<?> javaClass = resolveJavaClass(resolved);
            if (javaClass != null && javaClass.isInterface()) {
                interfaces.add(resolved);
            } else if (interfaceNames.contains(resolved)) {
                interfaces.add(resolved);
            } else {
                superClass = resolved;
            }
        }

        // 收集字段
        List<MirField> fields = new ArrayList<>();
        List<HirField> hirFields = new ArrayList<>();
        Set<String> fieldSet = new HashSet<>();
        for (HirDecl member : expr.getMembers()) {
            if (member instanceof HirField) {
                HirField hf = (HirField) member;
                fields.add(new MirField(hf.getName(), hirTypeToMir(hf.getType()), hf.getModifiers()));
                hirFields.add(hf);
                fieldSet.add(hf.getName());
            }
        }
        // 始终注册（即使为空），使 lowerVarRef 的 interpreterMode 保护逻辑能正确区分字段和外部变量
        classFieldNames.put(anonName, fieldSet);
        if (!"java/lang/Object".equals(superClass) && (classNames.contains(superClass) || externalTypeNames.contains(superClass))) {
            classSuperClass.put(anonName, superClass);
        }
        if (!interfaces.isEmpty()) {
            classInterfaceMap.put(anonName, interfaces);
        }
        Map<String, String> anonMethodDescs = new HashMap<>();
        for (HirDecl member : expr.getMembers()) {
            if (member instanceof HirFunction) {
                HirFunction mf = (HirFunction) member;
                if (!mf.isExtensionFunction() && !mf.getName().startsWith("<")) {
                    String interfaceDescriptor = findInterfaceMethodDescriptor(
                            interfaces, mf.getName(), mf.getParams().size());
                    anonMethodDescs.put(mf.getName(), interfaceDescriptor != null
                            ? interfaceDescriptor : buildHirMethodDescriptor(mf));
                }
            }
        }
        if (!anonMethodDescs.isEmpty()) {
            novaMethodDescs.put(anonName, anonMethodDescs);
        }

        // 降级成员方法（在 classFieldNames 注册之后，使方法体中的字段引用正确解析为 this.field）
        List<MirFunction> methods = new ArrayList<>();
        for (HirDecl member : expr.getMembers()) {
            if (member instanceof HirFunction) {
                MirFunction method = lowerFunction((HirFunction) member, anonName);
                String interfaceDescriptor = findInterfaceMethodDescriptor(
                        interfaces, method.getName(), method.getParams().size());
                if (interfaceDescriptor != null) {
                    method.setOverrideDescriptor(interfaceDescriptor);
                }
                methods.add(method);
            }
        }
        if (outerOwner != null) {
            fields.add(new MirField("$outer", MirType.ofObject(outerOwner), EnumSet.of(Modifier.PRIVATE, Modifier.FINAL)));
        }

        // 解析超类构造器描述符
        List<Expression> ctorArgs = expr.getSuperConstructorArgs();
        String superCtorDesc = null;
        if (!ctorArgs.isEmpty()) {
            Class<?> superJavaClass = resolveJavaClass(superClass);
            superCtorDesc = resolveConstructorDesc(superJavaClass, ctorArgs);
        }

        // 生成统一构造器：外部实例参数在前，父类构造参数随后，最后初始化匿名对象字段。
        boolean needsConstructor = !hirFields.isEmpty() || outerOwner != null || !ctorArgs.isEmpty();
        if (needsConstructor) {
            List<MirParam> ctorParams = new ArrayList<>();
            if (outerOwner != null) {
                ctorParams.add(new MirParam("$outer", MirType.ofObject(outerOwner)));
            }
            for (int i = 0; i < ctorArgs.size(); i++) {
                ctorParams.add(new MirParam("$super" + i, MirType.ofObject("java/lang/Object")));
            }

            MirFunction ctor = new MirFunction("<init>", MirType.ofVoid(),
                    ctorParams, EnumSet.of(Modifier.PUBLIC));
            MirBuilder ctorBuilder = new MirBuilder(ctor);
            ctorBuilder.newLocal("this", MirType.ofObject(anonName));

            int nextParamLocal = 1;
            if (outerOwner != null) {
                ctorBuilder.newLocal("$outer", MirType.ofObject(outerOwner));
                ctorBuilder.emitSetField(0, "$outer", nextParamLocal, expr.getLocation());
                nextParamLocal++;
            }

            int[] superArgLocals = new int[ctorArgs.size()];
            for (int i = 0; i < ctorArgs.size(); i++) {
                superArgLocals[i] = ctorBuilder.newLocal("$super" + i,
                        MirType.ofObject("java/lang/Object"));
                nextParamLocal++;
            }

            for (HirField hf : hirFields) {
                if (hf.getInitializer() != null) {
                    int initVal = lowerExpr(hf.getInitializer(), ctorBuilder);
                    ctorBuilder.emitSetField(0, hf.getName(), initVal, hf.getLocation());
                }
            }
            ctorBuilder.emitReturnVoid(expr.getLocation());

            if (!ctorArgs.isEmpty()) {
                ctor.setSuperInitArgLocals(superArgLocals);
                ctor.setSuperClassName(superClass);
                ctor.setSuperInitDescriptor(superCtorDesc);
            }
            methods.add(ctor);
        }

        // 创建匿名 MirClass
        MirClass anonClass = new MirClass(anonName, ClassKind.CLASS,
                EnumSet.of(Modifier.PUBLIC, Modifier.FINAL),
                superClass, interfaces,
                fields, methods);
        if (superCtorDesc != null) {
            anonClass.setSuperCtorDesc(superCtorDesc);
        }
        addGeneratedClass(anonClass);

        // 降级构造参数并发射 NEW_OBJECT
        int outerArgCount = outerOwner == null ? 0 : 1;
        int[] argLocals = new int[ctorArgs.size() + outerArgCount];
        if (outerOwner != null) {
            MirLocal outerThis = findThisLocal(builder);
            if (outerThis == null) {
                throw new IllegalStateException("匿名对象缺少外部实例: " + anonName);
            }
            argLocals[0] = outerThis.getIndex();
        }
        for (int i = 0; i < ctorArgs.size(); i++) {
            argLocals[i + outerArgCount] = lowerExpr(ctorArgs.get(i), builder);
        }
        return builder.emitNewObject(anonName, argLocals, expr.getLocation());
    }

    private String findInterfaceMethodDescriptor(List<String> interfaces, String methodName, int parameterCount) {
        for (String interfaceName : interfaces) {
            Class<?> javaInterface = resolveJavaClass(interfaceName);
            if (javaInterface != null && javaInterface.isInterface()) {
                for (java.lang.reflect.Method method : javaInterface.getMethods()) {
                    if (method.getName().equals(methodName)
                            && method.getParameterTypes().length == parameterCount
                            && method.getReturnType() == Void.TYPE) {
                        return org.objectweb.asm.Type.getMethodDescriptor(method);
                    }
                }
            }
            Map<String, String> descriptors = novaMethodDescs.get(interfaceName);
            if (descriptors == null) {
                continue;
            }
            String descriptor = descriptors.get(methodName);
            if (descriptor == null) {
                continue;
            }
            if (descriptorParameterCount(descriptor) == parameterCount
                    && descriptor.endsWith(")V")) {
                return descriptor;
            }
        }
        return null;
    }

    /**
     * Lambda 表达式 → 匿名类。
     * 生成包含 invoke 方法和捕获变量字段的匿名类。
     */
    private int lowerLambda(HirLambda expr, MirBuilder builder) {
        String lambdaName = currentEnclosingClassName + "$Lambda$" + (++anonymousClassCounter);
        generatedLambdaNames.add(lambdaName);
        SourceLocation loc = expr.getLocation();

        // 隐式 it 参数检测: 无显式参数但 body 引用了 "it" → 添加隐式参数
        boolean isImplicitIt = false;
        List<HirParam> effectiveParams = expr.getParams();
        if (effectiveParams.isEmpty()) {
            Set<String> bodyRefs = new LinkedHashSet<>();
            collectVarRefs(expr.getBody(), bodyRefs);
            if (bodyRefs.contains("it")) {
                effectiveParams = Collections.singletonList(
                        new HirParam(loc, "it", null, null, false));
                isImplicitIt = true;
            }
        }

        // 捕获分析: 收集 lambda body 中引用但不在参数中的外部变量
        Set<String> paramNames = new HashSet<>();
        for (HirParam p : effectiveParams) paramNames.add(p.getName());
        Set<String> refNames = new LinkedHashSet<>();
        deepVarRefCollection = true;  // 深度收集：包括嵌套 lambda body 中的引用（传递性捕获）
        collectVarRefs(expr.getBody(), refNames);
        deepVarRefCollection = false;
        // 过滤出真正的捕获变量（按当前词法作用域栈精确解析，避免兄弟块失效槽位串绑）
        FunctionScopeState outerScope = scopeState(builder);
        List<String> captures = new ArrayList<>();
        Set<String> localCaptureNames = new HashSet<>();
        for (String name : refNames) {
            if (paramNames.contains(name)) continue;
            if ("this".equals(name)) continue;
            // 1) 当前函数当前词法作用域内可见的局部变量
            int outerLocalIdx = resolveVisibleLocal(name, builder);
            boolean existsOuter = outerLocalIdx >= 0;
            boolean isLocalOrCaptured = existsOuter;
            // 2) 外层 lambda 的捕获变量（嵌套闭包：外层 lambda 捕获的变量存为 this.field）
            if (!existsOuter) {
                for (Set<String> enclosingCaptures : lambdaCaptureStack) {
                    if (enclosingCaptures.contains(name)) {
                        existsOuter = true;
                        if (outerScope.localCaptureFields.contains(name)) {
                            isLocalOrCaptured = true;
                        }
                        break;
                    }
                }
            }
            // 3) 当前实例字段也必须显式捕获。否则 lambda 降级后会在自身对象上
            // 解析同名字段，而不是读取定义 lambda 的外层实例字段。
            if (!existsOuter && currentEnclosingClassName != null) {
                Set<String> enclosingFields = classFieldNames.get(currentEnclosingClassName);
                if (enclosingFields != null && enclosingFields.contains(name)) {
                    existsOuter = true;
                }
            }
            // 局部变量及外层捕获优先于同名的全局函数、字段或静态导入。
            if (!existsOuter && (topLevelFunctionNames.contains(name)
                    || topLevelFieldNames.containsKey(name)
                    || staticImports.containsKey(name)
                    || resolveKnownNovaClassInternalName(name) != null)) {
                continue;
            }
            if (existsOuter) {
                captures.add(name);
                if (isLocalOrCaptured) {
                    localCaptureNames.add(name);
                }
            }
        }

        // 普通 lambda 的 this 必须保持词法作用域，不能把未限定成员调用解析到
        // 生成的 $Lambda$ 实例自身。为 lambda 保存外层 receiver，后续成员/方法
        // 解析通过 anonymousOuterOwners 回到外层 class。
        MirLocal enclosingThis = findThisLocal(builder);
        String enclosingOwner = null;
        if (enclosingThis != null && enclosingThis.getType() != null) {
            enclosingOwner = enclosingThis.getType().getClassName();
        }
        if (enclosingOwner != null && !captures.contains("$outer")) {
            captures.add("$outer");
            anonymousOuterOwners.put(lambdaName, enclosingOwner);
        }

        // 可变捕获检测: 在 lambda body 中被赋值的捕获变量需要 Object[1] boxing（按精确 localIndex 隔离）
        Set<String> assignedInBody = new HashSet<>();
        collectAssignedVarNames(expr.getBody(), assignedInBody);
        Set<String> lambdaBoxedCaptures = new HashSet<>();
        for (String capName : captures) {
            int origLocal = resolveVisibleLocal(capName, builder);
            if (origLocal >= 0) {
                if (assignedInBody.contains(capName)
                        && !outerScope.boxedLocalByOrigIndex.containsKey(origLocal)) {
                    // 创建 Object[1] 数组并存入当前值
                    int sizeConst = builder.emitConstInt(1, loc);
                    int boxArray = builder.emitNewArray(sizeConst, loc);
                    int zeroConst = builder.emitConstInt(0, loc);
                    builder.emitIndexSet(boxArray, zeroConst, origLocal, loc);
                    // 创建命名的 box 局部变量
                    int boxLocal = builder.newLocal(capName + "$box", MirType.ofObject("[Ljava/lang/Object;"));
                    builder.emitMoveTo(boxArray, boxLocal, loc);
                    outerScope.boxedLocalByOrigIndex.put(origLocal, boxLocal);
                }
                if (outerScope.boxedLocalByOrigIndex.containsKey(origLocal)) {
                    lambdaBoxedCaptures.add(capName);
                }
            } else if (outerScope.boxedCaptureFields.contains(capName)) {
                // 嵌套 lambda 传递外层已装箱的可变捕获字段
                lambdaBoxedCaptures.add(capName);
            }
        }

        // 1. 创建捕获变量字段
        List<MirField> fields = new ArrayList<>();
        for (String cap : captures) {
            MirType captureType = MirType.ofObject("java/lang/Object");
            if ("$outer".equals(cap) && enclosingOwner != null) {
                captureType = MirType.ofObject(enclosingOwner);
            }
            fields.add(new MirField(cap, captureType,
                    EnumSet.of(Modifier.PUBLIC)));
        }

        // 2. 创建构造器（将捕获变量存储到字段）
        // 注意: generateMethod 会自动插入 super() 调用
        List<MirParam> ctorParams = new ArrayList<>();
        for (String cap : captures) {
            MirType captureType = MirType.ofObject("java/lang/Object");
            if ("$outer".equals(cap) && enclosingOwner != null) {
                captureType = MirType.ofObject(enclosingOwner);
            }
            ctorParams.add(new MirParam(cap, captureType));
        }
        MirFunction ctorFunc = new MirFunction("<init>", MirType.ofVoid(),
                ctorParams, EnumSet.of(Modifier.PUBLIC));
        MirBuilder ctorBuilder = new MirBuilder(ctorFunc);
        ctorBuilder.newLocal("this", MirType.ofObject(lambdaName));
        for (MirParam p : ctorParams) {
            ctorBuilder.newLocal(p.getName(), p.getType());
        }
        // this.field = param（super() 由 MirCodeGenerator 自动生成）
        for (int i = 0; i < captures.size(); i++) {
            ctorBuilder.emitSetField(0, captures.get(i), i + 1, loc);
        }
        ctorBuilder.emitReturnVoid(loc);

        // 3. 创建 invoke 方法
        List<MirParam> invokeParams = new ArrayList<>();
        for (HirParam p : effectiveParams) {
            invokeParams.add(new MirParam(p.getName(), MirType.ofObject("java/lang/Object")));
        }
        MirFunction invokeFunc = new MirFunction("invoke",
                MirType.ofObject("java/lang/Object"),
                invokeParams, EnumSet.of(Modifier.PUBLIC));
        MirBuilder invokeBuilder = new MirBuilder(invokeFunc);
        scopeCallableLocals.put(invokeFunc, new HashSet<Integer>());
        FunctionScopeState invokeScope = new FunctionScopeState();
        invokeScope.boxedCaptureFields.addAll(lambdaBoxedCaptures);
        invokeScope.localCaptureFields.addAll(localCaptureNames);
        functionScopes.put(invokeFunc, invokeScope);
        invokeBuilder.newLocal("this", MirType.ofObject(lambdaName));
        for (int i = 0; i < invokeParams.size(); i++) {
            MirParam p = invokeParams.get(i);
            int paramLocal = invokeBuilder.newLocal(p.getName(), p.getType());
            bindLocal(invokeBuilder, p.getName(), paramLocal);
            // lambda 形参同样是调用方提供的动态值，允许 receiver lambda 调用语法。
            markScopeCallableLocal(invokeBuilder, paramLocal);
        }

        // 降级 lambda body（push 当前 lambda 的捕获变量，供嵌套 lambda 的捕获分析使用）
        // 隔离 loopStack：lambda 内的 break/continue 不应匹配外层循环（生成 throw LoopSignal）
        lambdaCaptureStack.push(new HashSet<>(captures));
        Deque<LoopContext> savedLoopStack = new ArrayDeque<>(loopStack);
        loopStack.clear();
        int savedScopeDepth = blockScopeDepth;
        blockScopeDepth = 0;
        AstNode body = expr.getBody();
        int result = lowerNode(body, invokeBuilder);
        blockScopeDepth = savedScopeDepth;
        loopStack.clear();
        loopStack.addAll(savedLoopStack);
        lambdaCaptureStack.pop();
        if (!invokeBuilder.getCurrentBlock().hasTerminator()) {
            if (result >= 0) {
                invokeBuilder.emitReturn(result, loc);
            } else {
                // invoke 返回 Object，空 body 时返回 null（不能用 void return）
                int nullVal = invokeBuilder.emitConstNull(loc);
                invokeBuilder.emitReturn(nullVal, loc);
            }
        }

        // 4. 创建 MirClass（实现 FunctionN 接口以避免反射调用）
        List<String> lambdaInterfaces;
        switch (invokeParams.size()) {
            case 0:  lambdaInterfaces = Collections.singletonList("com/novalang/runtime/Function0"); break;
            case 1:  lambdaInterfaces = Collections.singletonList(
                         isImplicitIt ? "com/novalang/runtime/ImplicitItFunction" : "com/novalang/runtime/Function1"); break;
            case 2:  lambdaInterfaces = Collections.singletonList("com/novalang/runtime/Function2"); break;
            case 3:  lambdaInterfaces = Collections.singletonList("com/novalang/runtime/Function3"); break;
            default: lambdaInterfaces = Collections.emptyList(); break;
        }
        List<MirFunction> methods = new ArrayList<>();
        methods.add(ctorFunc);
        methods.add(invokeFunc);
        MirClass lambdaClass = new MirClass(lambdaName, ClassKind.CLASS,
                EnumSet.of(Modifier.PUBLIC, Modifier.FINAL),
                "java/lang/Object", lambdaInterfaces,
                fields, methods);
        addGeneratedClass(lambdaClass);

        // 5. 加载捕获变量值并实例化（按当前词法作用域查找精确槽位）
        int[] captureLocals = new int[captures.size()];
        for (int i = 0; i < captures.size(); i++) {
            String capName = captures.get(i);
            if ("$outer".equals(capName) && enclosingThis != null) {
                captureLocals[i] = enclosingThis.getIndex();
                continue;
            }
            int capLocal = resolveVisibleLocal(capName, builder);
            if (capLocal >= 0) {
                Integer boxLocal = outerScope.boxedLocalByOrigIndex.get(capLocal);
                captureLocals[i] = boxLocal != null ? boxLocal : capLocal;
                continue;
            }
            // 非当前函数可见局部变量：可能是外层 lambda 捕获字段或外层类字段
            MirLocal thisLocal = findThisLocal(builder);
            if (thisLocal != null) {
                capLocal = builder.emitGetField(thisLocal.getIndex(), capName,
                        MirType.ofObject("java/lang/Object"), loc);
            } else {
                capLocal = builder.emitConstNull(loc);
            }
            captureLocals[i] = capLocal;
        }
        return builder.emitNewObject(lambdaName, captureLocals, loc);
    }

    /**
     * 解析显式静态导入的函数引用，保留真实的声明类、参数和返回值描述符。
     * @param owner 导入目标的 JVM 类名。
     * @param name 目标静态方法名。
     * @return 唯一公开静态方法。
     * @throws IllegalArgumentException 目标不可解析或存在无法消歧的重载。
     */
    private java.lang.reflect.Method resolveStaticFunctionReference(String owner, String name) {
        Class<?> ownerClass = resolveJavaClass(owner);
        if (ownerClass == null) {
            throw new IllegalArgumentException("Cannot resolve static function reference: " + owner + "." + name);
        }
        java.lang.reflect.Method selected = null;
        for (java.lang.reflect.Method method : ownerClass.getMethods()) {
            if (!method.getName().equals(name)
                    || !java.lang.reflect.Modifier.isStatic(method.getModifiers())
                    || method.isBridge() || method.isSynthetic()) {
                continue;
            }
            if (selected != null) {
                throw new IllegalArgumentException("Ambiguous static function reference: " + owner + "." + name);
            }
            selected = method;
        }
        if (selected == null) {
            throw new IllegalArgumentException("Cannot resolve static function reference: " + owner + "." + name);
        }
        return selected;
    }

    /**
     * 方法引用 ::funcName / obj::method / Type::new → FunctionN 包装类
     */
    private int lowerMethodRef(MethodRefExpr expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();

        // T::class — reified 类型参数的类名引用 → 返回 __reified_T 局部变量
        if ("class".equals(expr.getMethodName()) && expr.hasTarget()
                && expr.getTarget() instanceof Identifier) {
            String varName = ((Identifier) expr.getTarget()).getName();
            if (currentFunctionTypeParams.contains(varName)) {
                String localName = "__reified_" + varName;
                for (MirLocal local : builder.getFunction().getLocals()) {
                    if (localName.equals(local.getName())) {
                        return local.getIndex();
                    }
                }
            }
        }

        String refName = currentEnclosingClassName + "$MethodRef$" + (++anonymousClassCounter);
        String methodName = expr.getMethodName();

        if (!expr.hasTarget() && !expr.isConstructor()) {
            // 局部函数引用 ::localFunc → 直接返回当前词法作用域可见局部变量（嵌套函数已编译为 lambda）
            int visibleMethodLocal = resolveVisibleLocal(methodName, builder);
            if (visibleMethodLocal >= 0) {
                return visibleMethodLocal;
            }

            // 当前类 / object（含继承链与外层 lambda/匿名类捕获链）成员函数引用
            ImplicitMethodRef memberRef = resolveImplicitMethodRef(methodName, builder, loc);
            if (memberRef != null) {
                if (memberRef.isStatic) {
                    return emitStaticMethodRef(refName, memberRef.owner, methodName, memberRef.descriptor,
                            builder, loc);
                }
                return emitBoundMethodRef(refName, memberRef.receiverLocal, memberRef.owner, methodName,
                        memberRef.descriptor, builder, loc);
            }

            // 全局函数引用 ::funcName → 生成 FunctionN 包装类，invoke 转发到 $Module.funcName
            String desc = topLevelFuncDescs.get(methodName);
            String owner = moduleClassName;
            String targetMethodName = methodName;
            if (desc == null && staticImports.containsKey(methodName)) {
                String qualifiedName = staticImports.get(methodName);
                int separator = qualifiedName.lastIndexOf('.');
                owner = qualifiedName.substring(0, separator);
                targetMethodName = qualifiedName.substring(separator + 1);
                java.lang.reflect.Method importedMethod = resolveStaticFunctionReference(owner, targetMethodName);
                desc = buildJavaMethodDescriptor(importedMethod);
            }

            // 跨 evalRepl（desc 为 null）：直接从环境获取函数引用
            if (desc == null) {
                int nameConst = builder.emitConstString(methodName, loc);
                return builder.emitInvokeStatic(
                        scriptContextOwner() + "|get|(Ljava/lang/String;)Ljava/lang/Object;",
                        new int[]{nameConst}, MirType.ofObject("java/lang/Object"), loc);
            }

            return emitStaticMethodRef(refName, owner, targetMethodName, desc, builder, loc);
        }

        if (expr.isConstructor()) {
            // Type::new → 包装构造器调用
            int targetLocal = lowerExpr(expr.getTarget(), builder);
            String typeName = null;
            if (expr.getTarget() instanceof Identifier) {
                typeName = ((Identifier) expr.getTarget()).getName();
            }
            if (typeName == null) {
                return builder.emitConstNull(loc);
            }

            // 从构造器声明推断参数数量
            HirFunction ctorDecl = classConstructorDecls.get(typeName);
            if (ctorDecl == null) {
                // 跨 evalRepl: 类在当前模块中不可见 → 直接从环境加载 NovaClass
                // NovaClass 本身实现了 NovaCallable，可直接调用构造器
                int nameConst = builder.emitConstString(typeName, loc);
                return builder.emitInvokeStatic(
                        scriptContextOwner() + "|get|(Ljava/lang/String;)Ljava/lang/Object;",
                        new int[]{nameConst}, MirType.ofObject("java/lang/Object"), loc);
            }
            int paramCount = ctorDecl.getParams().size();

            List<MirParam> invokeParams = new ArrayList<>();
            for (int i = 0; i < paramCount; i++) {
                invokeParams.add(new MirParam("p" + i, MirType.ofObject("java/lang/Object")));
            }
            MirFunction invokeFunc = new MirFunction("invoke",
                    MirType.ofObject("java/lang/Object"), invokeParams, EnumSet.of(Modifier.PUBLIC));
            MirBuilder invokeBuilder = new MirBuilder(invokeFunc);
            invokeBuilder.newLocal("this", MirType.ofObject(refName));
            int[] argLocals = new int[paramCount];
            for (int i = 0; i < paramCount; i++) {
                argLocals[i] = invokeBuilder.newLocal("p" + i, MirType.ofObject("java/lang/Object"));
            }
            int created = invokeBuilder.emitNewObject(typeName, argLocals, loc);
            invokeBuilder.emitReturn(created, loc);

            MirFunction ctorFunc = new MirFunction("<init>", MirType.ofVoid(),
                    Collections.emptyList(), EnumSet.of(Modifier.PUBLIC));
            MirBuilder ctorBuilder = new MirBuilder(ctorFunc);
            ctorBuilder.newLocal("this", MirType.ofObject(refName));
            ctorBuilder.emitReturnVoid(loc);

            List<String> ifaces = functionInterfacesForArity(paramCount);

            List<MirFunction> methods = new ArrayList<>();
            methods.add(ctorFunc);
            methods.add(invokeFunc);
            MirClass refClass = new MirClass(refName, ClassKind.CLASS,
                    EnumSet.of(Modifier.PUBLIC, Modifier.FINAL),
                    "java/lang/Object", ifaces,
                    Collections.emptyList(), methods);
            addGeneratedClass(refClass);
            return builder.emitNewObject(refName, new int[0], loc);
        }

        if (expr.hasTarget()) {
            // obj::method → 捕获 obj，invoke 中调用 obj.method(args)
            int targetObj = lowerExpr(expr.getTarget(), builder);
            MirType targetType = targetObj >= 0 && targetObj < builder.getFunction().getLocals().size()
                    ? builder.getFunction().getLocals().get(targetObj).getType() : null;
            String targetOwner = targetType != null ? targetType.getClassName() : null;
            String desc = targetOwner != null ? lookupNovaMethodDescInherited(targetOwner, methodName) : null;
            if (targetOwner != null && desc != null && isNovaStaticMethod(targetOwner, methodName)) {
                return emitStaticMethodRef(refName, targetOwner, methodName, desc, builder, loc);
            }
            return emitBoundMethodRef(refName, targetObj, targetOwner, methodName, desc, builder, loc);
        }

        return builder.emitConstNull(loc);
    }

    /** 隐式成员函数引用解析结果。 */
    private static final class ImplicitMethodRef {
        final boolean isStatic;
        final int receiverLocal;
        final String owner;
        final String descriptor;

        ImplicitMethodRef(boolean isStatic, int receiverLocal, String owner, String descriptor) {
            this.isStatic = isStatic;
            this.receiverLocal = receiverLocal;
            this.owner = owner;
            this.descriptor = descriptor;
        }
    }

    private boolean isNovaStaticMethod(String owner, String methodName) {
        String current = owner;
        while (current != null) {
            Set<String> statics = novaStaticMethodNames.get(current);
            if (statics != null && statics.contains(methodName)) {
                return true;
            }
            Map<String, String> ownDescs = novaMethodDescs.get(current);
            if (ownDescs != null && ownDescs.containsKey(methodName)) {
                return false;
            }
            current = classSuperClass.get(current);
        }
        return false;
    }

    /**
     * 解析当前词法作用域内未限定成员函数引用 {@code ::methodName} 的目标类与接收者。
     * <p>支持带接收者 lambda、普通类/object 实例方法、父类/接口继承方法，以及嵌套 lambda/匿名对象
     * 沿 {@code $outer} 链捕获外层接收者的场景；先只读扫描命中深度，仅在真正命中时发射 {@code GET_FIELD}。</p>
     */
    private ImplicitMethodRef resolveImplicitMethodRef(String methodName, MirBuilder builder, SourceLocation loc) {
        if (currentReceiverLambda != null && receiverLocalIndex >= 0
                && receiverLocalIndex < builder.getFunction().getLocals().size()) {
            MirType recvType = builder.getFunction().getLocals().get(receiverLocalIndex).getType();
            String recvOwner = recvType != null ? recvType.getClassName() : null;
            if (recvOwner != null) {
                String desc = lookupNovaMethodDescInherited(recvOwner, methodName);
                if (desc != null) {
                    return new ImplicitMethodRef(isNovaStaticMethod(recvOwner, methodName),
                            receiverLocalIndex, recvOwner, desc);
                }
            }
        }

        MirLocal thisLocal = findThisLocal(builder);
        if (thisLocal != null && thisLocal.getType() != null && thisLocal.getType().getClassName() != null) {
            String scanOwner = thisLocal.getType().getClassName();
            int hops = 0;
            int matchedHops = -1;
            String matchedOwner = null;
            String matchedDesc = null;
            while (scanOwner != null) {
                if (!generatedLambdaNames.contains(scanOwner)) {
                    String desc = lookupNovaMethodDescInherited(scanOwner, methodName);
                    if (desc != null) {
                        matchedHops = hops;
                        matchedOwner = scanOwner;
                        matchedDesc = desc;
                        break;
                    }
                }
                String outerOwner = anonymousOuterOwners.get(scanOwner);
                if (outerOwner == null) {
                    break;
                }
                scanOwner = outerOwner;
                hops++;
            }
            if (matchedOwner != null) {
                if (isNovaStaticMethod(matchedOwner, methodName)) {
                    return new ImplicitMethodRef(true, -1, matchedOwner, matchedDesc);
                }
                int receiver = thisLocal.getIndex();
                String currentOwner = thisLocal.getType().getClassName();
                for (int step = 0; step < matchedHops; step++) {
                    String outerOwner = anonymousOuterOwners.get(currentOwner);
                    receiver = builder.emitGetField(receiver, "$outer", MirType.ofObject(outerOwner), loc);
                    currentOwner = outerOwner;
                }
                return new ImplicitMethodRef(false, receiver, matchedOwner, matchedDesc);
            }
        }

        if (currentEnclosingClassName != null) {
            String desc = lookupNovaMethodDescInherited(currentEnclosingClassName, methodName);
            if (desc != null) {
                if (isNovaStaticMethod(currentEnclosingClassName, methodName)) {
                    return new ImplicitMethodRef(true, -1, currentEnclosingClassName, desc);
                }
                if (objectNames.contains(currentEnclosingClassName)) {
                    int instance = builder.emitGetStatic(currentEnclosingClassName, "INSTANCE",
                            "L" + currentEnclosingClassName + ";",
                            MirType.ofObject(currentEnclosingClassName), loc);
                    return new ImplicitMethodRef(false, instance, currentEnclosingClassName, desc);
                }
            }
        }
        return null;
    }

    private List<String> functionInterfacesForArity(int paramCount) {
        if (paramCount >= 0 && paramCount <= 8) {
            return Collections.singletonList("com/novalang/runtime/Function" + paramCount);
        }
        return Collections.emptyList();
    }

    /** 生成转发到静态方法（顶层函数、静态导入或伴生静态方法）的 FunctionN 包装类。 */
    private int emitStaticMethodRef(String refName, String owner, String targetMethodName, String desc,
                                    MirBuilder builder, SourceLocation loc) {
        int paramCount = countDescParams(desc);
        List<MirParam> invokeParams = new ArrayList<>();
        for (int i = 0; i < paramCount; i++) {
            invokeParams.add(new MirParam("p" + i, MirType.ofObject("java/lang/Object")));
        }
        MirFunction invokeFunc = new MirFunction("invoke",
                MirType.ofObject("java/lang/Object"), invokeParams, EnumSet.of(Modifier.PUBLIC));
        MirBuilder invokeBuilder = new MirBuilder(invokeFunc);
        invokeBuilder.newLocal("this", MirType.ofObject(refName));
        int[] argLocals = new int[paramCount];
        for (int i = 0; i < paramCount; i++) {
            argLocals[i] = invokeBuilder.newLocal("p" + i, MirType.ofObject("java/lang/Object"));
        }
        String extra = owner + "|" + targetMethodName + "|" + desc;
        String retDescStr = desc.substring(desc.indexOf(')') + 1);
        MirType retType = descriptorToMirType(retDescStr);
        int result = invokeBuilder.emitInvokeStatic(extra, argLocals, retType, loc);
        if (retType.getKind() == MirType.Kind.VOID) {
            result = invokeBuilder.emitConstNull(loc);
        }
        invokeBuilder.emitReturn(result, loc);

        MirFunction ctorFunc = new MirFunction("<init>", MirType.ofVoid(),
                Collections.emptyList(), EnumSet.of(Modifier.PUBLIC));
        MirBuilder ctorBuilder = new MirBuilder(ctorFunc);
        ctorBuilder.newLocal("this", MirType.ofObject(refName));
        ctorBuilder.emitReturnVoid(loc);

        List<MirFunction> methods = new ArrayList<>();
        methods.add(ctorFunc);
        methods.add(invokeFunc);
        MirClass refClass = new MirClass(refName, ClassKind.CLASS,
                EnumSet.of(Modifier.PUBLIC, Modifier.FINAL),
                "java/lang/Object", functionInterfacesForArity(paramCount),
                Collections.emptyList(), methods);
        addGeneratedClass(refClass);
        return builder.emitNewObject(refName, new int[0], loc);
    }

    /** 生成绑定目标实例接收者的 FunctionN 包装类，invoke 中转发到目标实例方法。 */
    private int emitBoundMethodRef(String refName, int targetObj, String targetOwner,
                                   String methodName, String desc,
                                   MirBuilder builder, SourceLocation loc) {
        int paramCount = resolveBoundMethodRefArity(targetOwner, methodName, desc);

        List<MirField> fields = Collections.singletonList(
                new MirField("target", MirType.ofObject("java/lang/Object"), EnumSet.of(Modifier.PUBLIC)));

        MirFunction ctorFunc = new MirFunction("<init>", MirType.ofVoid(),
                Collections.singletonList(new MirParam("target", MirType.ofObject("java/lang/Object"))),
                EnumSet.of(Modifier.PUBLIC));
        MirBuilder ctorBuilder = new MirBuilder(ctorFunc);
        ctorBuilder.newLocal("this", MirType.ofObject(refName));
        ctorBuilder.newLocal("target", MirType.ofObject("java/lang/Object"));
        ctorBuilder.emitSetField(0, "target", 1, loc);
        ctorBuilder.emitReturnVoid(loc);

        List<MirParam> invokeParams = new ArrayList<>();
        for (int i = 0; i < paramCount; i++) {
            invokeParams.add(new MirParam("p" + i, MirType.ofObject("java/lang/Object")));
        }
        MirFunction invokeFunc = new MirFunction("invoke",
                MirType.ofObject("java/lang/Object"), invokeParams, EnumSet.of(Modifier.PUBLIC));
        MirBuilder invokeBuilder = new MirBuilder(invokeFunc);
        invokeBuilder.newLocal("this", MirType.ofObject(refName));
        int[] argLocals = new int[paramCount];
        for (int i = 0; i < paramCount; i++) {
            argLocals[i] = invokeBuilder.newLocal("p" + i, MirType.ofObject("java/lang/Object"));
        }
        int target = invokeBuilder.emitGetField(0, "target",
                MirType.ofObject("java/lang/Object"), loc);
        int result;
        if (targetOwner != null && desc != null) {
            String retDescStr = desc.substring(desc.indexOf(')') + 1);
            MirType retType = descriptorToMirType(retDescStr);
            if (interfaceNames.contains(targetOwner)) {
                result = invokeBuilder.emitInvokeInterfaceDesc(target, methodName, argLocals,
                        targetOwner, desc, retType, loc);
            } else {
                result = invokeBuilder.emitInvokeVirtualDesc(target, methodName, argLocals,
                        targetOwner, desc, retType, loc);
            }
            if (retType.getKind() == MirType.Kind.VOID) {
                result = invokeBuilder.emitConstNull(loc);
            }
        } else {
            result = emitDynamicInvoke(target, methodName, argLocals, invokeBuilder, loc);
        }
        invokeBuilder.emitReturn(result, loc);

        List<MirFunction> methods = new ArrayList<>();
        methods.add(ctorFunc);
        methods.add(invokeFunc);
        MirClass refClass = new MirClass(refName, ClassKind.CLASS,
                EnumSet.of(Modifier.PUBLIC, Modifier.FINAL),
                "java/lang/Object", functionInterfacesForArity(paramCount),
                fields, methods);
        addGeneratedClass(refClass);
        return builder.emitNewObject(refName, new int[]{targetObj}, loc);
    }

    private int resolveBoundMethodRefArity(String targetOwner, String methodName, String desc) {
        if (desc != null) {
            return countDescParams(desc);
        }
        if (targetOwner != null && !isKnownNovaType(targetOwner)) {
            Class<?> javaClass = resolveJavaClass(targetOwner);
            if (javaClass != null) {
                int matchedCount = -1;
                for (java.lang.reflect.Method m : javaClass.getMethods()) {
                    if (!m.getName().equals(methodName)
                            || java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                        continue;
                    }
                    int count = m.getParameterCount();
                    if (matchedCount < 0) {
                        matchedCount = count;
                    } else if (matchedCount != count) {
                        matchedCount = -1;
                        break;
                    }
                }
                if (matchedCount >= 0) {
                    return matchedCount;
                }
            }
        }
        return 1;
    }

    /** 从 JVM 描述符 "(Ljava/lang/Object;I)V" 计算参数个数 */
    private int countDescParams(String desc) {
        int count = 0;
        int i = 1; // skip '('
        while (i < desc.length() && desc.charAt(i) != ')') {
            if (desc.charAt(i) == 'L') {
                i = desc.indexOf(';', i) + 1;
            } else if (desc.charAt(i) == '[') {
                i++;
                continue;
            } else {
                i++;
            }
            count++;
        }
        return count;
    }

    private String resolveConstructorDesc(Class<?> javaClass, List<Expression> args) {
        if (javaClass == null || args.isEmpty()) return "()V";
        int argCount = args.size();

        // 收集参数数量匹配的构造器，按类型匹配评分排序
        java.lang.reflect.Constructor<?> best = null;
        int bestScore = -1;
        for (java.lang.reflect.Constructor<?> ctor : javaClass.getConstructors()) {
            if (ctor.getParameterCount() != argCount) continue;
            int score = scoreCtorMatch(ctor.getParameterTypes(), args);
            if (score > bestScore) {
                bestScore = score;
                best = ctor;
            }
        }
        if (best == null) return "()V";
        return buildCtorDesc(best.getParameterTypes());
    }

    private int scoreCtorMatch(Class<?>[] paramTypes, List<Expression> args) {
        int score = 0;
        for (int i = 0; i < args.size(); i++) {
            Expression arg = args.get(i);
            Class<?> pt = paramTypes[i];
            if (arg instanceof Literal) {
                LiteralKind kind = ((Literal) arg).getKind();
                if (kind == LiteralKind.STRING && pt == String.class) score += 10;
                else if (kind == LiteralKind.INT && (pt == int.class || pt == Integer.class)) score += 10;
                else if (kind == LiteralKind.LONG && (pt == long.class || pt == Long.class)) score += 10;
                else if (kind == LiteralKind.DOUBLE && (pt == double.class || pt == Double.class)) score += 10;
                else if (kind == LiteralKind.FLOAT && (pt == float.class || pt == Float.class)) score += 10;
                else if (kind == LiteralKind.BOOLEAN && (pt == boolean.class || pt == Boolean.class)) score += 10;
            }
            if (pt == Object.class) score += 1;
        }
        return score;
    }

    private String buildCtorDesc(Class<?>[] paramTypes) {
        StringBuilder desc = new StringBuilder("(");
        for (Class<?> pt : paramTypes) {
            if (pt == boolean.class) desc.append("Z");
            else if (pt == byte.class) desc.append("B");
            else if (pt == char.class) desc.append("C");
            else if (pt == short.class) desc.append("S");
            else if (pt == int.class) desc.append("I");
            else if (pt == long.class) desc.append("J");
            else if (pt == float.class) desc.append("F");
            else if (pt == double.class) desc.append("D");
            else desc.append("L").append(pt.getName().replace('.', '/')).append(";");
        }
        desc.append(")V");
        return desc.toString();
    }

    private int lowerLiteral(Literal lit, MirBuilder builder) {
        SourceLocation loc = lit.getLocation();
        switch (lit.getKind()) {
            case INT: return builder.emitConstInt((Integer) lit.getValue(), loc);
            case LONG: return builder.emitConstLong((Long) lit.getValue(), loc);
            case FLOAT: return builder.emitConstFloat((Float) lit.getValue(), loc);
            case DOUBLE: return builder.emitConstDouble((Double) lit.getValue(), loc);
            case STRING: return builder.emitConstString((String) lit.getValue(), loc);
            case REGEX: {
                String pattern = (String) lit.getValue();
                int strReg = builder.emitConstString(pattern, loc);
                InvokeDynamicInfo info = new InvokeDynamicInfo(
                        "compile",
                        "com/novalang/runtime/RegexLiteral",
                        "bootstrapRegexCompile",
                        "(Ljava/lang/String;)Lcom/novalang/runtime/NovaMap;");
                return builder.emitInvokeDynamic(info, new int[]{strReg},
                        MirType.ofObject("com/novalang/runtime/NovaMap"), loc);
            }
            case BOOLEAN: return builder.emitConstBool((Boolean) lit.getValue(), loc);
            case CHAR: return builder.emitConstChar((Character) lit.getValue(), loc);
            case UNIT:
                return builder.emitGetStatic(
                        "com/novalang/lang/Unit",
                        "INSTANCE",
                        "Lcom/novalang/lang/Unit;",
                        MirType.ofObject("com/novalang/lang/Unit"),
                        loc);
            case NULL: return builder.emitConstNull(loc);
            default: return builder.emitConstNull(loc);
        }
    }

    /** 脚本模式: 将寄存器值写回 NovaScriptContext */
    private void emitScriptContextSet(MirBuilder builder, String varName, int valueReg, SourceLocation loc) {
        int nameConst = builder.emitConstString(varName, loc);
        builder.emitInvokeStatic(
                scriptContextOwner() + "|set|(Ljava/lang/String;Ljava/lang/Object;)V",
                new int[]{nameConst, valueReg},
                MirType.ofVoid(), loc);
    }

    private int lowerVarRef(Identifier ref, MirBuilder builder) {
        FunctionScopeState currentScope = scopeState(builder);
        int visibleLocal = resolveVisibleLocal(ref.getName(), builder);
        if (visibleLocal >= 0) {
            // 装箱可变捕获：外部作用域通过当前精确槽位对应的 Object[] box 访问
            Integer boxLocal = currentScope.boxedLocalByOrigIndex.get(visibleLocal);
            if (boxLocal != null) {
                int zeroConst = builder.emitConstInt(0, ref.getLocation());
                return builder.emitIndexGet(boxLocal, zeroConst,
                        MirType.ofObject("java/lang/Object"), ref.getLocation());
            }
            // 未被块级变量遮蔽的顶层 var → GETSTATIC（可能被其他函数/闭包修改）
            if (currentScope.topLevelVarLocalIndices.contains(visibleLocal)) {
                return builder.emitGetStatic(moduleClassName, ref.getName(),
                        "Ljava/lang/Object;",
                        MirType.ofObject("java/lang/Object"), ref.getLocation());
            }
            // lazy 变量透明解包：仅当命中的正是 lazy 变量本身对应的槽位
            int[] lazyInfo = lazyVarLocals.get(ref.getName());
            if (lazyInfo != null && lazyInfo[0] == visibleLocal) {
                int lambdaLocal = lazyInfo[0], cacheLocal = lazyInfo[1], doneLocal = lazyInfo[2];
                SourceLocation loc = ref.getLocation();
                // if (!done) { cache = lambda(); done = true }
                BasicBlock initBlock = builder.newBlock();
                BasicBlock mergeBlock = builder.newBlock();
                builder.emitBranch(doneLocal, mergeBlock.getId(), initBlock.getId(), loc);
                builder.switchToBlock(initBlock);
                // 调用 lambda: invokedynamic bootstrapInvoke 分派 invoke()
                InvokeDynamicInfo dynInfo = new InvokeDynamicInfo(
                        "invoke", "com/novalang/runtime/NovaBootstrap", "bootstrapInvoke",
                        "(Ljava/lang/Object;)Ljava/lang/Object;");
                int result = builder.emitInvokeDynamic(dynInfo, new int[]{lambdaLocal},
                        MirType.ofObject("java/lang/Object"), loc);
                builder.emitMoveTo(result, cacheLocal, loc);
                builder.emitMoveTo(builder.emitConstBool(true, loc), doneLocal, loc);
                builder.emitGoto(mergeBlock.getId(), loc);
                builder.switchToBlock(mergeBlock);
                return cacheLocal;
            }
            return visibleLocal;
        }
        // 顶层 var → GETSTATIC（从其他函数/lambda 访问且未被当前 lambda 装箱捕获时）
        if (topLevelFieldNames.containsKey(ref.getName())
                && !Boolean.TRUE.equals(topLevelFieldNames.get(ref.getName()))
                && !currentScope.boxedCaptureFields.contains(ref.getName())) {
            return builder.emitGetStatic(moduleClassName, ref.getName(),
                    "Ljava/lang/Object;",
                    MirType.ofObject("java/lang/Object"), ref.getLocation());
        }
        // 顶层 val → GETSTATIC（从顶层函数访问时，无同名局部变量）
        if (topLevelFieldNames.containsKey(ref.getName())
                && !currentScope.boxedCaptureFields.contains(ref.getName())) {
            return builder.emitGetStatic(moduleClassName, ref.getName(),
                    "Ljava/lang/Object;",
                    MirType.ofObject("java/lang/Object"), ref.getLocation());
        }
        // 接收者 Lambda 上下文：this 引用返回接收者对象
        if ("this".equals(ref.getName()) && currentReceiverLambda != null) {
            return receiverLocalIndex;
        }
        // StdlibRegistry 常量 → GETSTATIC（优先于 this.field，避免全局常量被误解析为字段）
        StdlibRegistry.ConstantInfo constInfo = StdlibRegistry.getConstant(ref.getName());
        if (constInfo != null) {
            return builder.emitGetStatic(constInfo.jvmOwner, constInfo.jvmFieldName,
                    constInfo.jvmDescriptor, descriptorToMirType(constInfo.jvmDescriptor),
                    ref.getLocation());
        }
        // Java 静态字段导入优先于 lambda/类的 this 成员回退。
        String staticQualifiedName = staticImports.get(ref.getName());
        if (staticQualifiedName != null) {
            int lastDot = staticQualifiedName.lastIndexOf('.');
            if (lastDot > 0 && lastDot < staticQualifiedName.length() - 1) {
                String className = staticQualifiedName.substring(0, lastDot);
                String memberName = staticQualifiedName.substring(lastDot + 1);
                String extra = "$JavaStaticField|" + className + "|" + memberName;
                return builder.emitInvokeStatic(extra, new int[0],
                        MirType.ofObject("java/lang/Object"), ref.getLocation());
            }
        }
        // 未找到：如果当前函数有 this（或扩展函数的 $this），尝试作为字段/成员访问
        for (MirLocal local : builder.getFunction().getLocals()) {
            if (local.getName().equals("this") || local.getName().equals("$this")) {
                // 自定义 getter → 调用 get$fieldName()
                MirType thisType = local.getType();
                String outerOwner = anonymousOuterOwners.get(thisType.getClassName());
                if (thisType.getKind() == MirType.Kind.OBJECT && thisType.getClassName() != null
                        && customGetters.contains(thisType.getClassName() + ":" + ref.getName())) {
                    return builder.emitInvokeVirtualDesc(local.getIndex(), "get$" + ref.getName(),
                            new int[0], thisType.getClassName(), "()Ljava/lang/Object;",
                            MirType.ofObject("java/lang/Object"), ref.getLocation());
                }
                // 枚举内置属性: name/ordinal → 调用 this.name()/this.ordinal()（实际访问 $name/$ordinal 隐藏字段）
                if (thisType.getKind() == MirType.Kind.OBJECT && thisType.getClassName() != null
                        && enumClassNames.contains(thisType.getClassName())
                        && ("name".equals(ref.getName()) || "ordinal".equals(ref.getName()))) {
                    String desc = "()Ljava/lang/Object;";
                    return builder.emitInvokeVirtualDesc(local.getIndex(), ref.getName(), new int[0],
                            thisType.getClassName(), desc,
                            MirType.ofObject("java/lang/Object"), ref.getLocation());
                }
                // 对已知用户定义类，检查是否有该字段/方法，避免把全局变量当成 this.field
                // 跳过: Lambda 匿名类（捕获字段不在 classFieldNames）、$Module 容器类
                String thisClassName = thisType.getClassName();
                if (thisType.getKind() == MirType.Kind.OBJECT
                        && thisClassName != null
                        && !thisClassName.contains("$Lambda$")
                        && !thisClassName.equals(moduleClassName)
                        && classFieldNames.containsKey(thisClassName)) {
                    String className = thisType.getClassName();
                    // 沿继承链查找字段（子类 → 父类）
                    boolean hasField = false;
                    boolean chainComplete = true;
                    String cur = className;
                    while (cur != null) {
                        Set<String> fields = classFieldNames.get(cur);
                        if (fields != null && fields.contains(ref.getName())) {
                            hasField = true;
                            break;
                        }
                        String parent = classSuperClass.get(cur);
                        if (parent != null && !classFieldNames.containsKey(parent)) {
                            // 父类来自外部模块（跨 evalRepl），字段信息不完整
                            chainComplete = false;
                            break;
                        }
                        cur = parent;
                    }
                    boolean hasMethod = hasNovaMethod(className, ref.getName());
                    boolean hasOuterMember = false;
                    if (outerOwner != null) {
                        Set<String> outerFields = classFieldNames.get(outerOwner);
                        hasOuterMember = outerFields != null && outerFields.contains(ref.getName());
                        if (!hasOuterMember) {
                            hasOuterMember = hasNovaMethod(outerOwner, ref.getName());
                        }
                    }
                    if (!hasField && !hasMethod && !hasOuterMember && chainComplete) {
                        break; // 继续查找 StdlibRegistry 常量和环境变量
                    }
                    // chainComplete=false 时，可能是继承的字段 → fall through 到 GET_FIELD
                }
                // Lambda 类：非捕获变量通过 scopeReceiver 访问
                // MirInterpreter: GET_FIELD this.name → executeGetField 回退到 scopeReceiver
                // MirCodeGenerator: invokedynamic getMember（lambda 类没有该字段，需运行时分派）
                if (thisType.getKind() == MirType.Kind.OBJECT
                        && thisType.getClassName() != null
                        && thisType.getClassName().contains("$Lambda$")
                        && !lambdaCaptureStack.isEmpty()
                        && !lambdaCaptureStack.peek().contains(ref.getName())) {
                    // 生成 GET_FIELD（MirInterpreter 通过 scopeReceiver 重定向）
                    // MirCodeGenerator 对 Lambda 类的 GET_FIELD 不会生成 GETFIELD（见下方 break 条件）
                    // 改为直接生成 INVOKE_DYNAMIC bootstrapGetMember
                    InvokeDynamicInfo getInfo = new InvokeDynamicInfo(
                            ref.getName(), "com/novalang/runtime/NovaBootstrap", "bootstrapGetMember",
                            "(Ljava/lang/Object;)Ljava/lang/Object;");
                    return builder.emitInvokeDynamic(getInfo, new int[]{local.getIndex()},
                            MirType.ofObject("java/lang/Object"), ref.getLocation());
                }
                if (outerOwner != null && !currentScope.localCaptureFields.contains(ref.getName())) {
                    Set<String> outerFields = classFieldNames.get(outerOwner);
                    if (outerFields != null && outerFields.contains(ref.getName())) {
                        int outerValue = builder.emitGetField(local.getIndex(), "$outer",
                                MirType.ofObject(outerOwner), ref.getLocation());
                        return builder.emitGetField(outerValue, ref.getName(),
                                MirType.ofObject("java/lang/Object"), ref.getLocation());
                    }
                }
                int fieldVal = builder.emitGetField(local.getIndex(), ref.getName(),
                        MirType.ofObject("java/lang/Object"), ref.getLocation());
                // 装箱可变捕获：lambda 内部通过 this.field 访问 Object[] → 解包 field[0]
                if (currentScope.boxedCaptureFields.contains(ref.getName())) {
                    int zeroConst = builder.emitConstInt(0, ref.getLocation());
                    return builder.emitIndexGet(fieldVal, zeroConst,
                            MirType.ofObject("java/lang/Object"), ref.getLocation());
                }
                return fieldVal;
            }
        }
        if (!staticWildcardImports.isEmpty()) {
            String extra = "$JavaStaticField|" + joinStaticImportClasses() + "|" + ref.getName();
            return builder.emitInvokeStatic(extra, new int[0],
                    MirType.ofObject("java/lang/Object"), ref.getLocation());
        }
        // 脚本模式: 未解析变量通过 NovaScriptContext.get(name) 读取 Bindings
        if (scriptMode) {
            int nameConst = builder.emitConstString(ref.getName(), ref.getLocation());
            return builder.emitInvokeStatic(
                    scriptContextOwner() + "|get|(Ljava/lang/String;)Ljava/lang/Object;",
                    new int[]{nameConst},
                    MirType.ofObject("java/lang/Object"), ref.getLocation());
        }
        // 兜底：返回 null（避免创建未初始化的局部变量）
        return builder.emitConstNull(ref.getLocation());
    }

    /**
     * 判断 Identifier 是否已经被值命名空间占用。
     *
     * <p>Java import 同时提供类型名和构造器入口，但不能遮蔽 Nova 的局部值、参数、
     * 顶层值、函数或当前接收者字段。只有没有值绑定时，Identifier 才代表 Java 类字面量。</p>
     */
    private boolean hasVisibleValueBinding(String name, MirBuilder builder) {
        if (resolveVisibleLocal(name, builder) >= 0) {
            return true;
        }
        if (topLevelFieldNames.containsKey(name)) {
            return true;
        }
        if (topLevelFunctionNames.contains(name)) {
            return true;
        }
        if (localFunctionDecls.containsKey(name)) {
            return true;
        }
        for (MirLocal local : builder.getFunction().getLocals()) {
            if (!"this".equals(local.getName()) && !"$this".equals(local.getName())) {
                continue;
            }
            MirType receiverType = local.getType();
            if (receiverType.getKind() != MirType.Kind.OBJECT
                    || receiverType.getClassName() == null) {
                continue;
            }
            String className = receiverType.getClassName();
            while (className != null) {
                Set<String> fields = classFieldNames.get(className);
                if (fields != null && fields.contains(name)) {
                    return true;
                }
                className = classSuperClass.get(className);
            }
        }
        return false;
    }

    private int lowerBinary(BinaryExpr expr, MirBuilder builder) {
        if (expr.getOperator() == BinaryExpr.BinaryOp.AND
                || expr.getOperator() == BinaryExpr.BinaryOp.OR) {
            return lowerLogicalShortCircuit(expr, builder);
        }

        // TO: "a" to 1 → NovaPair.of(left, right)
        if (expr.getOperator() == BinaryExpr.BinaryOp.TO) {
            int left = lowerExpr(expr.getLeft(), builder);
            int right = lowerExpr(expr.getRight(), builder);
            SourceLocation loc = expr.getLocation();
            return builder.emitInvokeStatic(
                    "com/novalang/runtime/NovaPair|of|(Ljava/lang/Object;Ljava/lang/Object;)Lcom/novalang/runtime/NovaPair;",
                    new int[]{left, right},
                    MirType.ofObject("com/novalang/runtime/NovaPair"), loc);
        }

        int left = lowerExpr(expr.getLeft(), builder);
        int right = lowerExpr(expr.getRight(), builder);

        // IN / NOT_IN: right.contains(left) → INVOKEINTERFACE Collection.contains
        if (expr.getOperator() == BinaryExpr.BinaryOp.IN || expr.getOperator() == BinaryExpr.BinaryOp.NOT_IN) {
            int result = builder.emitInvokeInterfaceDesc(right, "contains", new int[]{left},
                    "java/util/Collection", "(Ljava/lang/Object;)Z",
                    MirType.ofBoolean(), expr.getLocation());
            if (expr.getOperator() == BinaryExpr.BinaryOp.NOT_IN) {
                return builder.emitUnary(UnaryOp.NOT, result, MirType.ofBoolean(), expr.getLocation());
            }
            return result;
        }

        // 运算符重载: 左操作数为 Nova 类 → 调用对应方法 (ADD→plus 等)
        String opMethod = getOperatorMethodName(expr.getOperator());
        if (opMethod != null) {
            MirType leftType = left >= 0 && left < builder.getFunction().getLocals().size()
                    ? builder.getFunction().getLocals().get(left).getType() : null;
            if (leftType != null && leftType.getKind() == MirType.Kind.OBJECT
                    && leftType.getClassName() != null
                    && classNames.contains(leftType.getClassName())) {
                String owner = leftType.getClassName();
                if (hasNovaMethod(owner, opMethod)) {
                    String desc = lookupNovaMethodDesc(owner, opMethod, 1);
                    MirType retType = inferNovaMethodReturnType(owner, opMethod, desc);
                    return builder.emitInvokeVirtualDesc(left, opMethod, new int[]{right},
                            owner, desc, retType, expr.getLocation());
                }
            }
        }

        // 比较运算符重载: LT/GT/LE/GE 在 Nova 类上 → 调用 compareTo() 再与 0 比较
        if (expr.getOperator() == BinaryExpr.BinaryOp.LT || expr.getOperator() == BinaryExpr.BinaryOp.GT
                || expr.getOperator() == BinaryExpr.BinaryOp.LE || expr.getOperator() == BinaryExpr.BinaryOp.GE) {
            MirType leftType = left >= 0 && left < builder.getFunction().getLocals().size()
                    ? builder.getFunction().getLocals().get(left).getType() : null;
            if (leftType != null && leftType.getKind() == MirType.Kind.OBJECT
                    && leftType.getClassName() != null
                    && classNames.contains(leftType.getClassName())
                    && hasNovaMethod(leftType.getClassName(), "compareTo")) {
                String owner = leftType.getClassName();
                String desc = lookupNovaMethodDesc(owner, "compareTo", 1);
                int cmpResult = builder.emitInvokeVirtualDesc(left, "compareTo", new int[]{right},
                        owner, desc, MirType.ofInt(), expr.getLocation());
                int zero = builder.emitConstInt(0, expr.getLocation());
                BinaryOp cmpOp = mapBinaryOp(expr.getOperator());
                return builder.emitBinary(cmpOp, cmpResult, zero, MirType.ofBoolean(), expr.getLocation());
            }
        }

        BinaryOp op = mapBinaryOp(expr.getOperator());
        MirType resultType = hirTypeToMir(expr.getType());
        // 当结果类型为泛型 Object 且两个操作数均为 INT 时，推导结果为 INT
        if (resultType.getKind() == MirType.Kind.OBJECT
                && "java/lang/Object".equals(resultType.getClassName())) {
            List<MirLocal> locals = builder.getFunction().getLocals();
            MirType lt = left >= 0 && left < locals.size() ? locals.get(left).getType() : null;
            MirType rt = right >= 0 && right < locals.size() ? locals.get(right).getType() : null;
            if (lt != null && rt != null && lt.getKind() == MirType.Kind.INT
                    && rt.getKind() == MirType.Kind.INT) {
                resultType = MirType.ofInt();
            }
        }
        return builder.emitBinary(op, left, right, resultType, expr.getLocation());
    }

    /**
     * && / || 通过 CFG 分支实现短路求值，避免在左侧已决定结果时执行右侧。
     */
    private int lowerLogicalShortCircuit(BinaryExpr expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();
        int left = lowerExpr(expr.getLeft(), builder);
        boolean isAnd = expr.getOperator() == BinaryExpr.BinaryOp.AND;

        int resultLocal = builder.emitConstBool(!isAnd, loc);
        BasicBlock rightBlock = builder.newBlock();
        BasicBlock shortCircuitBlock = builder.newBlock();
        BasicBlock mergeBlock = builder.newBlock();

        if (isAnd) {
            builder.emitBranch(left, rightBlock.getId(), shortCircuitBlock.getId(), loc);
        } else {
            builder.emitBranch(left, shortCircuitBlock.getId(), rightBlock.getId(), loc);
        }

        builder.switchToBlock(shortCircuitBlock);
        int shortCircuitValue = builder.emitConstBool(!isAnd, loc);
        builder.emitMoveTo(shortCircuitValue, resultLocal, loc);
        builder.emitGoto(mergeBlock.getId(), loc);

        builder.switchToBlock(rightBlock);
        int right = lowerExpr(expr.getRight(), builder);
        if (!builder.getCurrentBlock().hasTerminator()) {
            builder.emitMoveTo(right, resultLocal, loc);
            builder.emitGoto(mergeBlock.getId(), loc);
        }

        builder.switchToBlock(mergeBlock);
        return resultLocal;
    }

    private static String getOperatorMethodName(BinaryExpr.BinaryOp op) {
        switch (op) {
            case ADD: return "plus";
            case SUB: return "minus";
            case MUL: return "times";
            case DIV: return "div";
            case MOD: return "rem";
            default: return null;
        }
    }

    private int lowerUnary(UnaryExpr expr, MirBuilder builder) {
        int operand = lowerExpr(expr.getOperand(), builder);
        SourceLocation loc = expr.getLocation();

        // INC/DEC: x++ → x = x + 1（返回旧值/新值取决于 prefix/postfix）
        if (expr.getOperator() == UnaryExpr.UnaryOp.INC || expr.getOperator() == UnaryExpr.UnaryOp.DEC) {
            String methodName = expr.getOperator() == UnaryExpr.UnaryOp.INC ? "inc" : "dec";
            // 检查运算符重载（自定义类 inc/dec 方法）
            MirType operandType = operand >= 0 && operand < builder.getFunction().getLocals().size()
                    ? builder.getFunction().getLocals().get(operand).getType() : null;
            if (operandType != null && operandType.getKind() == MirType.Kind.OBJECT
                    && operandType.getClassName() != null
                    && hasNovaMethod(operandType.getClassName(), methodName)) {
                int oldVal = -1;
                if (expr.isPostfix()) {
                    oldVal = builder.emitMove(operand, MirType.ofObject("java/lang/Object"), loc);
                }
                String owner = operandType.getClassName();
                String desc = lookupNovaMethodDesc(owner, methodName, 0);
                MirType retType = inferNovaMethodReturnType(owner, methodName, desc);
                int newVal = builder.emitInvokeVirtualDesc(operand, methodName, new int[0],
                        owner, desc, retType, loc);
                builder.emitMoveTo(newVal, operand, loc);
                // 写回变量到 $Module 静态字段 + NovaScriptContext
                if (expr.getOperand() instanceof Identifier) {
                    String vn = ((Identifier) expr.getOperand()).getName();
                    if (topLevelFieldNames.containsKey(vn) && !Boolean.TRUE.equals(topLevelFieldNames.get(vn))) {
                        builder.emitPutStatic(moduleClassName, vn, "Ljava/lang/Object;", operand, loc);
                    }
                    if (scriptMode) emitScriptContextSet(builder, vn, operand, loc);
                }
                return expr.isPostfix() ? oldVal : operand;
            }
            int oldVal = -1;
            if (expr.isPostfix()) {
                // 后缀：保存旧值
                oldVal = builder.emitMove(operand, MirType.ofObject("java/lang/Object"), loc);
            }
            int one = builder.emitConstInt(1, loc);
            BinaryOp binOp = expr.getOperator() == UnaryExpr.UnaryOp.INC ? BinaryOp.ADD : BinaryOp.SUB;
            int newVal = builder.emitBinary(binOp, operand, one, MirType.ofInt(), loc);
            builder.emitMoveTo(newVal, operand, loc);
            // 隐式 this.field 写回：++count 中 count 可能是 this.count
            if (expr.getOperand() instanceof Identifier) {
                String varName = ((Identifier) expr.getOperand()).getName();
                // 顶层 var → PUTSTATIC + ScriptContext
                if (topLevelFieldNames.containsKey(varName) && !Boolean.TRUE.equals(topLevelFieldNames.get(varName))) {
                    builder.emitPutStatic(moduleClassName, varName, "Ljava/lang/Object;", operand, loc);
                    if (scriptMode) emitScriptContextSet(builder, varName, operand, loc);
                } else {
                    boolean isLocal = false;
                    for (MirLocal local : builder.getFunction().getLocals()) {
                        if (local.getName().equals(varName)) { isLocal = true; break; }
                    }
                    if (!isLocal) {
                        for (MirLocal local : builder.getFunction().getLocals()) {
                            if ("this".equals(local.getName()) || "$this".equals(local.getName())) {
                                builder.emitSetField(local.getIndex(), varName, operand, loc);
                                break;
                            }
                        }
                    }
                    // 脚本模式: 写回变量到 NovaScriptContext
                    if (scriptMode) {
                        emitScriptContextSet(builder, varName, operand, loc);
                    }
                }
            }
            return expr.isPostfix() ? oldVal : operand;
        }

        // 运算符重载: NEG 在 Nova 类上 → 调用 unaryMinus()
        if (expr.getOperator() == UnaryExpr.UnaryOp.NEG) {
            MirType operandType = operand >= 0 && operand < builder.getFunction().getLocals().size()
                    ? builder.getFunction().getLocals().get(operand).getType() : null;
            if (operandType != null && operandType.getKind() == MirType.Kind.OBJECT
                    && operandType.getClassName() != null
                    && classNames.contains(operandType.getClassName())) {
                String owner = operandType.getClassName();
                if (hasNovaMethod(owner, "unaryMinus")) {
                    String desc = lookupNovaMethodDesc(owner, "unaryMinus", 0);
                    MirType retType = inferNovaMethodReturnType(owner, "unaryMinus", desc);
                    return builder.emitInvokeVirtualDesc(operand, "unaryMinus", new int[0],
                            owner, desc, retType, loc);
                }
            }
        }

        UnaryOp op;
        switch (expr.getOperator()) {
            case NOT: op = UnaryOp.NOT; break;
            case POS: op = UnaryOp.POS; break;
            case BNOT: op = UnaryOp.BNOT; break;
            default: op = UnaryOp.NEG; break;
        }
        return builder.emitUnary(op, operand, hirTypeToMir(expr.getType()), expr.getLocation());
    }

    private int lowerCall(HirCall expr, MirBuilder builder) {
        if (hasPlaceholderArg(expr)) return lowerPartialApplicationCall(expr, builder);
        if (expr.getCallee() instanceof Identifier) {
            String name = ((Identifier) expr.getCallee()).getName();
            if ("println".equals(name) || "print".equals(name))
                return lowerPrintCall(name, expr, builder);
            if ("classOf".equals(name) && expr.getArgs().size() == 1)
                return lowerClassOfCall(expr, builder);
            // 用户定义的类构造器优先于同名 stdlib 函数（允许遮蔽 Ok/Err 等内置名）
            if (resolveKnownNovaClassInternalName(name) != null) {
                int r = lowerClassConstructorAndReceiverCall(name, expr, builder);
                if (r >= 0) return r;
            }
            // 用户定义的顶层函数优先于同名 stdlib 函数
            if (topLevelFunctionNames.contains(name)) return lowerTopLevelFunctionCall(name, expr, builder);
            // 显式/别名静态导入优先于 stdlib，且不依赖编译期 ClassLoader 可见性
            { int r = lowerStaticImportCall(name, expr, builder); if (r >= 0) return r; }
            { int r = lowerStdlibNativeFunctionCall(name, expr, builder); if (r >= 0) return r; }
            { int r = lowerStdlibSupplierLambdaCall(name, expr, builder); if (r >= 0) return r; }
            { int r = tryStdlibReceiverLambdaCall(name, expr, builder); if (r >= 0) return r; }
            { int r = lowerBuiltinModuleFunction(name, expr, builder); if (r >= 0) return r; }
            if ("Array".equals(name) && !expr.getArgs().isEmpty())
                return lowerArrayConstructorCall(name, expr, builder);
            { int r = lowerClassConstructorAndReceiverCall(name, expr, builder); if (r >= 0) return r; }
            // 最后才解析类实例成员，避免 lambda 中的全局函数被误绑定到 lambda 对象。
            { int r = trySelfMethodCall(name, expr, builder); if (r >= 0) return r; }
            return lowerPipeCallExpr(name, expr, builder);
        }

        { int r = tryJavaTypeOrQualifiedCall(expr, builder); if (r >= 0) return r; }
        return lowerFunctionTypeInvocation(expr, builder);
    }

    /** Java 静态导入裸调用（包括 import static C.*）。 */
    private int lowerStaticImportCall(String name, HirCall expr, MirBuilder builder) {
        String qualifiedName = staticImports.get(name);
        String classNamesValue;
        String memberName = name;
        if (qualifiedName != null) {
            int lastDot = qualifiedName.lastIndexOf('.');
            if (lastDot <= 0 || lastDot == qualifiedName.length() - 1) {
                return -1;
            }
            classNamesValue = qualifiedName.substring(0, lastDot);
            memberName = qualifiedName.substring(lastDot + 1);
        } else {
            if (staticWildcardImports.isEmpty()) {
                return -1;
            }
            classNamesValue = joinStaticImportClasses();
        }

        int[] args = lowerArgs(expr.getArgs(), builder);
        String extra = "$JavaStaticImport|" + classNamesValue + "|" + memberName;
        MirType resultType = MirType.ofObject("java/lang/Object");
        if (qualifiedName != null) {
            Class<?> owner = resolveJavaClass(classNamesValue);
            if (owner != null) {
                java.lang.reflect.Method method = findJavaStaticMethod(owner, memberName, inferJavaArgTypes(args, builder));
                if (method != null && method.getReturnType() != void.class) {
                    resultType = javaReturnTypeToMir(method.getReturnType());
                }
            }
        }
        return builder.emitInvokeStatic(extra, args, resultType, expr.getLocation());
    }

    private String joinStaticImportClasses() {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < staticWildcardImports.size(); i++) {
            if (i > 0) {
                result.append(',');
            }
            result.append(staticWildcardImports.get(i));
        }
        return result.toString();
    }

    private boolean hasPlaceholderArg(HirCall expr) {
        for (Expression argExpr : expr.getArgs()) {
            if (argExpr instanceof Identifier && "_".equals(((Identifier) argExpr).getName())) {
                return true;
            }
        }
        return false;
    }

    /** 内置模块函数 → INVOKESTATIC。返回 -1 表示不匹配 */
    /**
     * 反射发现模块类的 public static 方法，注册到 builtinModuleFunctions。
     * @param moduleClass JVM 内部类名（如 "com/novalang/runtime/interpreter/stdlib/StdlibIOCompiled"）
     * @param symbol 指定符号名（null 表示通配符导入，注册所有方法）
     */
    private void discoverModuleFunctions(String moduleClass, String symbol) {
        String className = moduleClass.replace('/', '.');
        Class<?> cls = null;
        try {
            cls = Class.forName(className, false, HirToMirLowering.class.getClassLoader());
        } catch (ClassNotFoundException ignored) {
            // 尝试上下文 ClassLoader（Bukkit 等插件环境）
            try {
                ClassLoader tcl = Thread.currentThread().getContextClassLoader();
                if (tcl != null) cls = Class.forName(className, false, tcl);
            } catch (ClassNotFoundException ignored2) {}
        }
        if (cls == null) return; // 编译类不在 classpath（纯编译场景），跳过
        for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (!java.lang.reflect.Modifier.isPublic(mod) || !java.lang.reflect.Modifier.isStatic(mod)) continue;
            Class<?> returnType = m.getReturnType();
            if (returnType.isPrimitive() || returnType.isArray()) continue;
            Class<?>[] paramTypes = m.getParameterTypes();
            boolean allObjectParams = true;
            for (Class<?> paramType : paramTypes) {
                if (paramType != Object.class) {
                    allObjectParams = false;
                    break;
                }
            }
            if (!allObjectParams) continue;
            String name = m.getName();
            if (symbol != null && !name.equals(symbol)) continue;
            int paramCount = paramTypes.length;
            String returnInternalName = returnType.getName().replace('.', '/');
            StringBuilder desc = new StringBuilder("(");
            for (int i = 0; i < paramCount; i++) desc.append("Ljava/lang/Object;");
            desc.append(")L").append(returnInternalName).append(";");
            builtinModuleFunctions.put(name, moduleClass + "|" + name + "|" + desc);
            builtinModuleFunctionReturnTypes.put(name, MirType.ofObject(returnInternalName));
        }
    }

    private int lowerBuiltinModuleFunction(String name, HirCall expr, MirBuilder builder) {
        String extra = builtinModuleFunctions.get(name);
        if (extra == null) return -1;
        int[] args = lowerArgs(expr.getArgs(), builder);
        MirType returnType = builtinModuleFunctionReturnTypes.getOrDefault(
                name, MirType.ofObject("java/lang/Object"));
        return builder.emitInvokeStatic(extra, args, returnType, expr.getLocation());
    }

    /** StdlibRegistry NativeFunction → INVOKESTATIC。返回 -1 表示不匹配 */
    private int lowerStdlibNativeFunctionCall(String name, HirCall expr, MirBuilder builder) {
        StdlibRegistry.NativeFunctionInfo nfInfo = StdlibRegistry.getNativeFunction(name);
        if (nfInfo != null) {
            // scriptMode: 所有 stdlib 函数走动态解析（允许用户 Nova.define 覆盖）
            if (scriptMode) return -1;
        }
        if (nfInfo != null && (expr.getArgs().size() == nfInfo.arity || nfInfo.arity == -1)) {
            String extra = nfInfo.jvmOwner + "|" + nfInfo.jvmMethodName + "|" + nfInfo.jvmDescriptor;
            String retDescStr = nfInfo.jvmDescriptor.substring(nfInfo.jvmDescriptor.indexOf(')') + 1);
            MirType retType = descriptorToMirType(retDescStr);
            if (nfInfo.arity == -1) {
                // varargs: 打包参数到 Object[] 数组
                SourceLocation loc = expr.getLocation();
                int sizeConst = builder.emitConstInt(expr.getArgs().size(), loc);
                int arrLocal = builder.emitNewArray(sizeConst, loc);
                for (int i = 0; i < expr.getArgs().size(); i++) {
                    int argVal = lowerExpr(expr.getArgs().get(i), builder);
                    int idxConst = builder.emitConstInt(i, loc);
                    builder.emitIndexSet(arrLocal, idxConst, argVal, loc);
                }
                return builder.emitInvokeStatic(extra, new int[]{arrLocal}, retType, loc);
            }
            int[] args = lowerArgs(expr.getArgs(), builder);
            return builder.emitInvokeStatic(extra, args, retType, expr.getLocation());
        }
        return -1;
    }

    /** StdlibRegistry SupplierLambda（如 async）→ 编译 lambda 后调用 AsyncHelper.run。返回 -1 表示不匹配 */
    private int lowerStdlibSupplierLambdaCall(String name, HirCall expr, MirBuilder builder) {
        StdlibRegistry.SupplierLambdaInfo slInfo = StdlibRegistry.getSupplierLambda(name);
        if (slInfo != null && expr.getArgs().size() == 1) {
            int lambdaInst = lowerExpr(expr.getArgs().get(0), builder);
            String extra = "com/novalang/runtime/stdlib/AsyncHelper|run|(Ljava/lang/Object;)Ljava/lang/Object;";
            return builder.emitInvokeStatic(extra, new int[]{lambdaInst},
                    MirType.ofObject("java/util/concurrent/CompletableFuture"),
                    expr.getLocation());
        }
        return -1;
    }

    /** StdlibRegistry ReceiverLambda（buildString / buildList 等）。返回 -1 表示不匹配 */
    private int tryStdlibReceiverLambdaCall(String name, HirCall expr, MirBuilder builder) {
        StdlibRegistry.ReceiverLambdaInfo rlInfo = StdlibRegistry.getReceiverLambda(name);
        if (rlInfo != null && expr.getArgs().size() == 1) {
            return lowerReceiverLambdaCall(rlInfo, expr, builder);
        }
        return -1;
    }

    /** Array(size) / Array(size, initLambda) 构造 */
    private int lowerArrayConstructorCall(String name, HirCall expr, MirBuilder builder) {
        if (expr.getArgs().size() == 1) {
            int size = lowerExpr(expr.getArgs().get(0), builder);
            // Array<T> → 原始类型数组特化
            if (expr.getTypeArgs() != null && !expr.getTypeArgs().isEmpty()) {
                HirType elemType = expr.getTypeArgs().get(0);
                if (elemType instanceof PrimitiveType) {
                    String arrayDesc = primitiveKindToArrayDesc(((PrimitiveType) elemType).getKind());
                    if (arrayDesc != null) {
                        return builder.emitNewTypedArray(size, arrayDesc, expr.getLocation());
                    }
                }
            }
            return builder.emitNewArray(size, expr.getLocation());
        }
        // Array(size, initLambda) → INVOKE_STATIC $Module|Array（运行时由 Builtins 处理）
        int[] args = lowerArgs(expr.getArgs(), builder);
        String extra = "$Module|Array|" + MethodDescriptor.allObjectDesc(args.length);
        return builder.emitInvokeStatic(extra, args,
                MirType.ofObject("java/lang/Object"), expr.getLocation());
    }

    /** 类构造器调用 + 接收者 Lambda 上下文路由。返回 -1 表示不匹配 */
    private int lowerClassConstructorAndReceiverCall(String name, HirCall expr, MirBuilder builder) {
        // 类构造器调用 → NEW_OBJECT
        String classInternalName = resolveKnownNovaClassInternalName(name);
        if (classInternalName != null) {
            List<Expression> effectiveArgs = resolveConstructorCallArgs(classInternalName, expr);
            int[] args = lowerArgs(effectiveArgs, builder);
            return builder.emitNewObject(classInternalName, args, expr.getLocation());
        }

        // Java 类构造器调用（显式 import java）→ NEW_OBJECT
        String javaInternalName = javaImports.get(name);
        if (javaInternalName != null) {
            int[] args = lowerArgs(expr.getArgs(), builder);
            return builder.emitNewObject(javaInternalName, args, expr.getLocation());
        }

        // 接收者 Lambda 上下文：将未解析的调用路由到接收者对象
        if (currentReceiverLambda != null) {
            boolean isLocal = false;
            for (MirLocal local : builder.getFunction().getLocals()) {
                if (local.getName().equals(name)) { isLocal = true; break; }
            }
            if (!isLocal) {
                int[] args = lowerArgs(expr.getArgs(), builder);
                return lowerReceiverMethodCall(name, args, expr.getLocation(), builder);
            }
        }

        return -1;
    }

    /** 自方法调用: this.method(args) → INVOKE_VIRTUAL on this。返回 -1 表示非自方法调用需回退 */
    private int trySelfMethodCall(String name, HirCall expr, MirBuilder builder) {
        MirLocal thisLocal = findThisLocal(builder);
        boolean isLocalVar = false;
        for (MirLocal local : builder.getFunction().getLocals()) {
            if (local.getName().equals(name)) { isLocalVar = true; break; }
        }
        if (thisLocal != null && !isLocalVar) {
            // 安全检查: StdlibRegistry 已知全局函数不是 this.method，跳过自方法调用
            // 但 Object 通用方法（toString 等）在 scopeReceiver 上总是可用，保留自方法调用
            if (StdlibRegistry.get(name) != null && !OBJECT_METHOD_NAMES.contains(name)) {
                return -1;
            }
            // （编译器侧不改动 lambda 方法分派——运行时通过 scopeReceiver/ScriptContext 回退处理）
            StdlibRegistry.ReceiverLambdaInfo rl = StdlibRegistry.getReceiverLambda(name);
            if (rl != null && expr.getArgs().size() == 1) {
                return lowerReceiverLambdaCall(rl, expr, builder);
            }
            String owner = thisLocal.getType().getClassName();
            if (owner == null) owner = "java/lang/Object";
            String outerOwner = anonymousOuterOwners.get(owner);
            if (outerOwner != null
                    && lookupNovaMethodDescInherited(owner, name) == null
                    && lookupNovaMethodDescInherited(outerOwner, name) != null) {
                int outerTarget = builder.emitGetField(thisLocal.getIndex(), "$outer",
                        MirType.ofObject(outerOwner), expr.getLocation());
                int[] args = lowerArgs(expr.getArgs(), builder);
                String desc = ensureDescriptorArity(outerOwner, name,
                        lookupNovaMethodDesc(outerOwner, name, args.length), args.length);
                MirType retType = inferNovaMethodReturnType(outerOwner, name, desc);
                int result = builder.emitInvokeVirtualDesc(outerTarget, name, args,
                        outerOwner, desc, retType, expr.getLocation());
                if (result >= 0) {
                    return result;
                }
                return builder.emitConstNull(expr.getLocation());
            }
            // 字段调用（如 lambda 字段 f(x)）: 先 GETFIELD 再 INVOKEINTERFACE
            Set<String> fields = classFieldNames.get(owner);
            Map<String, String> methodDescs = novaMethodDescs.get(owner);
            boolean isFieldNotMethod = fields != null && fields.contains(name)
                    && (methodDescs == null || !methodDescs.containsKey(name));
            // Lambda 类捕获的嵌套函数变量：也走字段调用路径
            if (!isFieldNotMethod && owner != null && owner.contains("$Lambda$")
                    && !lambdaCaptureStack.isEmpty() && lambdaCaptureStack.peek().contains(name)) {
                isFieldNotMethod = true;
            }
            if (isFieldNotMethod) {
                int fieldVal = builder.emitGetField(thisLocal.getIndex(), name,
                        MirType.ofObject("java/lang/Object"), expr.getLocation());
                int[] args = lowerArgs(expr.getArgs(), builder);
                String funcInterface;
                switch (args.length) {
                    case 0:  funcInterface = "com/novalang/runtime/Function0"; break;
                    case 1:  funcInterface = "com/novalang/runtime/Function1"; break;
                    case 2:  funcInterface = "com/novalang/runtime/Function2"; break;
                    case 3:  funcInterface = "com/novalang/runtime/Function3"; break;
                    default:
                        return emitLambdaInvokerCall(fieldVal, args, builder, expr.getLocation());
                }
                String funcDesc = MethodDescriptor.allObjectDesc(args.length);
                return builder.emitInvokeInterfaceDesc(fieldVal, "invoke", args,
                        funcInterface, funcDesc,
                        MirType.ofObject("java/lang/Object"), expr.getLocation());
            }
            if (hasJavaTypesExtensionForReceiver(owner, name, expr.getArgs().size())) {
                int[] args = lowerArgs(expr.getArgs(), builder);
                return emitDynamicInvoke(thisLocal.getIndex(), name, args, builder, expr.getLocation());
            }
            // 真实类中，仅对已知类方法生成自调用，未知函数回退到 invokedynamic
            // Lambda 类保留自调用：scopeReceiver 在运行时重定向 this（apply/run/with 依赖此机制）
            // 继承链不完整时保留自调用：父类方法可能在之前的 evalRepl 中注册
            boolean isLambdaClass = owner != null && owner.contains("$Lambda$");
            // Lambda 类始终自调用（MirInterpreter scopeReceiver 重定向）
            // MirCodeGenerator 对 Lambda 类的 INVOKE_VIRTUAL 生成 invokedynamic
            boolean shouldSelfCall = isLambdaClass;
            if (!isLambdaClass) {
                boolean canCheckInherited = isInheritanceChainComplete(owner);
                // 已知方法 或 继承链不完整 → 生成自调用
                shouldSelfCall = !(canCheckInherited && lookupNovaMethodDescInherited(owner, name) == null);
            }
            if (shouldSelfCall) {
                int[] args = lowerArgs(expr.getArgs(), builder);
                String desc = ensureDescriptorArity(owner, name,
                        lookupNovaMethodDesc(owner, name, args.length), args.length);
                MirType retType = inferNovaMethodReturnType(owner, name, desc);
                int result;
                if (interfaceNames.contains(owner)) {
                    result = builder.emitInvokeInterfaceDesc(thisLocal.getIndex(), name, args,
                            owner, desc, retType, expr.getLocation());
                } else {
                    result = builder.emitInvokeVirtualDesc(thisLocal.getIndex(), name, args,
                            owner, desc, retType, expr.getLocation());
                }
                if (result >= 0) {
                    return result;
                }
                // void 调用已经完成；返回 Unit/null 寄存器，不能以 -1 让调用方再次走动态回退。
                return builder.emitConstNull(expr.getLocation());
            }
        }
        return -1;
    }

    /** 管道/未知函数回退: f(args) → $PipeCall 运行时分派 */
    private int lowerPipeCallExpr(String name, HirCall expr, MirBuilder builder) {
        boolean isLocalVar = false;
        for (MirLocal local : builder.getFunction().getLocals()) {
            if (local.getName().equals(name)) { isLocalVar = true; break; }
        }
        // 命名参数：需要走 $PipeCall 运行时分派（编译期不知道目标函数参数列表）
        if (!isLocalVar && expr.getNamedArgs() != null && !expr.getNamedArgs().isEmpty()) {
            // 跳到下面的 scriptMode $PipeCall 路径处理命名参数
        } else if (!isLocalVar && (!expr.getArgs().isEmpty()
                || (expr.getTypeArgs() != null && !expr.getTypeArgs().isEmpty()))) {
            int[] args = lowerArgs(expr.getArgs(), builder);

            // 无 spread + 无 typeArgs → invokedynamic bootstrapStaticInvoke
            boolean hasSpread = expr.hasSpread();
            boolean hasTypeArgs = expr.getTypeArgs() != null && !expr.getTypeArgs().isEmpty();
            if (!hasSpread && !hasTypeArgs) {
                StringBuilder descBuilder = new StringBuilder("(");
                for (int i = 0; i < args.length; i++) {
                    descBuilder.append("Ljava/lang/Object;");
                }
                descBuilder.append(")Ljava/lang/Object;");
                InvokeDynamicInfo pipeInfo = new InvokeDynamicInfo(
                        name, "com/novalang/runtime/NovaBootstrap", "bootstrapStaticInvoke",
                        descBuilder.toString());
                return builder.emitInvokeDynamic(pipeInfo, args,
                        MirType.ofObject("java/lang/Object"), expr.getLocation());
            }

            // 带 spread/typeArgs → 保持 $PipeCall（运行时展开）
            String extra = "$PipeCall|" + name;
            // spread 参数: 编码 spread 索引到 methodName 中供运行时展开
            if (hasSpread) {
                StringBuilder sb = new StringBuilder();
                for (int j = 0; j < expr.getArgs().size(); j++) {
                    if (expr.isSpread(j)) {
                        if (sb.length() > 0) sb.append(',');
                        sb.append(j);
                    }
                }
                extra = "$PipeCall|" + name + "%spread:" + sb;
            }
            // reified 类型参数: 附加到 extra 中供运行时解析
            if (hasTypeArgs) {
                StringBuilder sb = new StringBuilder(extra).append('#');
                for (int j = 0; j < expr.getTypeArgs().size(); j++) {
                    if (j > 0) sb.append(',');
                    sb.append(hirTypeDisplayName(expr.getTypeArgs().get(j)));
                }
                extra = sb.toString();
            }
            return builder.emitInvokeStatic(extra, args,
                    MirType.ofObject("java/lang/Object"), expr.getLocation());
        }
        // isLocalVar 或无参数无类型实参：回退到函数类型调用
        // 局部函数默认参数 + 命名参数
        HirFunction localFunc = localFunctionDecls.get(name);
        if (localFunc != null) {
            List<Expression> filled = mergeArgsWithDefaults(expr, localFunc);
            HirCall filledCall = new HirCall(expr.getLocation(), expr.getType(),
                    expr.getCallee(), expr.getTypeArgs(), filled);
            return lowerFunctionTypeInvocation(filledCall, builder);
        }
        // scriptMode 编译模式: 未解析的裸调用走 $PipeCall 运行时分派
        if (scriptMode && !isLocalVar) {
            Map<String, Expression> namedArgs = expr.getNamedArgs();
            if (namedArgs != null && !namedArgs.isEmpty()) {
                // 命名参数编码: "funcName@named:positionalCount:key1,key2"
                // 位置参数先 lower，命名参数值按 key 顺序追加
                int[] positionalArgs = lowerArgs(expr.getArgs(), builder);
                StringBuilder nameList = new StringBuilder();
                List<Integer> namedVals = new ArrayList<>();
                for (Map.Entry<String, Expression> e : namedArgs.entrySet()) {
                    if (nameList.length() > 0) nameList.append(',');
                    nameList.append(e.getKey());
                    namedVals.add(lowerExpr(e.getValue(), builder));
                }
                int[] allArgs = new int[positionalArgs.length + namedVals.size()];
                System.arraycopy(positionalArgs, 0, allArgs, 0, positionalArgs.length);
                for (int i = 0; i < namedVals.size(); i++) {
                    allArgs[positionalArgs.length + i] = namedVals.get(i);
                }
                String extra = name + "@named:" + positionalArgs.length + ":" + nameList;
                return builder.emitInvokeStatic("$PipeCall|" + extra, allArgs,
                        MirType.ofObject("java/lang/Object"), expr.getLocation());
            }
            int[] args = lowerArgs(expr.getArgs(), builder);
            return builder.emitInvokeStatic("$PipeCall|" + name, args,
                    MirType.ofObject("java/lang/Object"), expr.getLocation());
        }
        return lowerFunctionTypeInvocation(expr, builder);
    }

    /** Java.type()/限定Java类名构造器/方法调用。返回 -1 表示不匹配 */
    private int tryJavaTypeOrQualifiedCall(HirCall expr, MirBuilder builder) {
        // Java.type("className")(...) → NEW_OBJECT
        // 安全策略方法黑名单在 MirInterpreter 的 NEW_OBJECT 处理中守卫（hasMethodRestrictions 时跳过集合快捷转换）
        if (expr.getCallee() instanceof HirCall) {
            String javaClassName = extractJavaTypeClassName((HirCall) expr.getCallee());
            if (javaClassName != null) {
                String internalName = javaClassName.replace('.', '/');
                int[] args = lowerArgs(expr.getArgs(), builder);
                return builder.emitNewObject(internalName, args, expr.getLocation());
            }
        }

        // 限定 Java 类名构造器调用: java.lang.StringBuilder() → NEW_OBJECT
        if (expr.getCallee() instanceof MemberExpr) {
            NestedJavaClassPath nestedPath = resolveNestedJavaClassPath(expr.getCallee());
            if (nestedPath != null && nestedPath.memberName == null) {
                int[] args = lowerArgs(expr.getArgs(), builder);
                return builder.emitNewObject(
                        nestedPath.owner.getName().replace('.', '/'), args, expr.getLocation());
            }
            String qualifiedName = extractQualifiedName(expr.getCallee());
            if (qualifiedName != null) {
                Class<?> javaClass = resolveJavaClass(qualifiedName);
                if (javaClass != null) {
                    String internalName = qualifiedName.replace('.', '/');
                    int[] args = lowerArgs(expr.getArgs(), builder);
                    return builder.emitNewObject(internalName, args, expr.getLocation());
                }
            }
            // 方法调用: target.method(args) → INVOKE_VIRTUAL
            return lowerMethodCall((MemberExpr) expr.getCallee(), expr, builder);
        }

        return -1;
    }

    /** 函数类型调用: callee(args) → INVOKE_VIRTUAL/INVOKEINTERFACE invoke */
    private int lowerFunctionTypeInvocation(HirCall expr, MirBuilder builder) {
        int callee = lowerExpr(expr.getCallee(), builder);
        int[] args = lowerArgs(expr.getArgs(), builder);
        // 尝试获取 callee 的具体类型（如 lambda 类），使用正确的 owner
        MirType calleeType = callee >= 0 && callee < builder.getFunction().getLocals().size()
                ? builder.getFunction().getLocals().get(callee).getType() : null;
        if (calleeType != null && calleeType.getKind() == MirType.Kind.OBJECT
                && calleeType.getClassName() != null
                && !"java/lang/Object".equals(calleeType.getClassName())) {
            String owner = calleeType.getClassName();
            String desc = MethodDescriptor.allObjectDesc(args.length);
            return builder.emitInvokeVirtualDesc(callee, "invoke", args,
                    owner, desc, MirType.ofObject("java/lang/Object"),
                    expr.getLocation());
        }
        // callee 类型为 Object — 可能是 FunctionN lambda、NovaJavaClass 构造器、NovaCallable 等
        // 统一走 invokedynamic 分派，由 NovaBootstrap 在运行时根据实际类型选择正确的调用路径
        // （避免 CHECKCAST FunctionN 对 NovaJavaClass 等非 FunctionN 类型的 ClassCastException）
        InvokeDynamicInfo dynInfo = new InvokeDynamicInfo(
                "invoke", "com/novalang/runtime/NovaBootstrap", "bootstrapInvoke",
                MethodDescriptor.allObjectDesc(args.length + 1));
        int[] allOps = new int[args.length + 1];
        allOps[0] = callee;
        System.arraycopy(args, 0, allOps, 1, args.length);
        return builder.emitInvokeDynamic(dynInfo, allOps,
                MirType.ofObject("java/lang/Object"), expr.getLocation());
    }

    /**
     * classOf(ClassName) → LDC Class + INVOKESTATIC NovaClassInfo.fromJavaClass(Class)
     */
    private int lowerClassOfCall(HirCall expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();
        Expression arg = expr.getArgs().get(0);

        // 已知类名 Identifier 走 CONST_CLASS 路径（编译期解析）
        // 变量 Identifier 走表达式路径（运行时解析）
        if (arg instanceof Identifier && (resolveKnownNovaClassInternalName(((Identifier) arg).getName()) != null
                || resolveJavaClass(((Identifier) arg).getName()) != null)) {
            String className = ((Identifier) arg).getName();
            // 解析类名
            String internalName = className;
            String novaClassName = resolveKnownNovaClassInternalName(className);
            if (novaClassName != null) {
                internalName = novaClassName;
            } else {
                Class<?> javaClass = resolveJavaClass(className);
                internalName = javaClass.getName().replace('.', '/');
            }
            int classLocal = builder.emitConstClass(internalName, loc);
            String extra = "com/novalang/runtime/interpreter/reflect/NovaClassInfo|fromJavaClass|(Ljava/lang/Class;)Lcom/novalang/runtime/interpreter/reflect/NovaClassInfo;";
            return builder.emitInvokeStatic(extra, new int[]{classLocal},
                    MirType.ofObject("com/novalang/runtime/interpreter/reflect/NovaClassInfo"), loc);
        }

        // classOf(expr) — 直接传 NovaValue，StaticMethodDispatcher 处理 NovaClass/NovaObject/NovaExternalObject
        int objLocal = lowerExpr(arg, builder);
        String extra = "com/novalang/runtime/interpreter/reflect/NovaClassInfo|fromJavaClass|(Ljava/lang/Class;)Lcom/novalang/runtime/interpreter/reflect/NovaClassInfo;";
        return builder.emitInvokeStatic(extra, new int[]{objLocal},
                MirType.ofObject("com/novalang/runtime/interpreter/reflect/NovaClassInfo"), loc);
    }

    /**
     * 接收者 Lambda 内联编译（buildString / buildList / buildMap / buildSet）。
     * 生成: NEW receiverType → 执行 lambda body → finalizer → 结果
     */
    private int lowerReceiverLambdaCall(StdlibRegistry.ReceiverLambdaInfo info,
                                         HirCall expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();

        // 1. 创建接收者对象: NEW receiverType + <init>()V
        int receiver = builder.emitNewObject(info.receiverType, new int[]{}, loc);

        // 2. 保存并设置接收者上下文
        StdlibRegistry.ReceiverLambdaInfo savedLambda = currentReceiverLambda;
        int savedLocal = receiverLocalIndex;
        currentReceiverLambda = info;
        receiverLocalIndex = receiver;

        // 3. 取出 lambda 参数并内联其 body
        Expression lambdaArg = expr.getArgs().get(0);
        if (lambdaArg instanceof HirLambda) {
            AstNode body = ((HirLambda) lambdaArg).getBody();
            lowerNode(body, builder);
        }

        // 4. 恢复上下文
        currentReceiverLambda = savedLambda;
        receiverLocalIndex = savedLocal;

        // 5. 调用 finalizer（如 toString）并返回结果
        if (info.finalizerMethod != null) {
            return builder.emitInvokeVirtualDesc(receiver, info.finalizerMethod, new int[]{},
                    info.receiverType, "()" + info.returnTypeDesc,
                    descriptorToMirType(info.returnTypeDesc), loc);
        } else {
            return receiver;
        }
    }

    /**
     * 接收者 Lambda 上下文中的方法调用 → INVOKEVIRTUAL on receiver
     */
    private int lowerReceiverMethodCall(String methodName, int[] args,
                                         SourceLocation loc, MirBuilder builder) {
        String receiverType = currentReceiverLambda.receiverType;
        Class<?> cls = resolveJavaClass(receiverType);
        if (cls != null) {
            java.lang.reflect.Method m = findJavaMethod(cls, methodName, args.length);
            if (m != null) {
                String desc = buildJavaMethodDescriptor(m);
                String retDesc = desc.substring(desc.indexOf(')') + 1);
                MirType retType = descriptorToMirType(retDesc);
                return builder.emitInvokeVirtualDesc(receiverLocalIndex, methodName, args,
                        receiverType, desc, retType, loc);
            }
        }
        // 兜底: 全 Object 签名
        String desc = MethodDescriptor.allObjectDesc(args.length);
        return builder.emitInvokeVirtualDesc(receiverLocalIndex, methodName, args,
                receiverType, desc, MirType.ofObject("java/lang/Object"), loc);
    }

    /**
     * 顶层函数调用 → INVOKESTATIC $Module.name(args)
     */
    private int lowerTopLevelFunctionCall(String name, HirCall expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();
        HirFunction hirFunc = topLevelFunctionDecls.get(name);

        // 跨 REPL 命名参数：hirFunc 不可用时无法编译期合并 → 走 $PipeCall 运行时分派
        Map<String, Expression> namedArgs = expr.getNamedArgs();
        if (hirFunc == null && namedArgs != null && !namedArgs.isEmpty()) {
            int[] positionalArgs = lowerArgs(expr.getArgs(), builder);
            StringBuilder nameList = new StringBuilder();
            List<Integer> namedVals = new ArrayList<>();
            for (Map.Entry<String, Expression> e : namedArgs.entrySet()) {
                if (nameList.length() > 0) nameList.append(',');
                nameList.append(e.getKey());
                namedVals.add(lowerExpr(e.getValue(), builder));
            }
            int[] allArgs = new int[positionalArgs.length + namedVals.size()];
            System.arraycopy(positionalArgs, 0, allArgs, 0, positionalArgs.length);
            for (int i = 0; i < namedVals.size(); i++) {
                allArgs[positionalArgs.length + i] = namedVals.get(i);
            }
            String extra = "$PipeCall|" + name + "@named:" + positionalArgs.length + ":" + nameList;
            return builder.emitInvokeStatic(extra, allArgs,
                    MirType.ofObject("java/lang/Object"), loc);
        }

        // spread 调用: 展开列表参数到单独的位置参数
        if (expr.hasSpread() && hirFunc != null) {
            return lowerTopLevelSpreadCall(name, expr, hirFunc, builder, loc);
        }
        // vararg 调用: 将多余参数打包为 ArrayList
        if (hirFunc != null && hasVarargParam(hirFunc)) {
            return lowerTopLevelVarargCall(name, expr, hirFunc, builder, loc);
        }
        List<Expression> effectiveArgs = mergeArgsWithDefaults(expr, hirFunc);
        int[] args = lowerArgs(effectiveArgs, builder);
        String desc = topLevelFuncDescs.get(name);
        if (desc == null) {
            desc = MethodDescriptor.allObjectDesc(args.length);
        }
        String extra = moduleClassName + "|" + name + "|" + desc;
        String retDescStr = desc.substring(desc.indexOf(')') + 1);
        MirType retType = descriptorToMirType(retDescStr);
        return builder.emitInvokeStatic(extra, args, retType, loc);
    }

    /**
     * spread 调用顶层函数: sum(..args) → 从列表中按索引提取元素后调用 INVOKESTATIC
     */
    private int lowerTopLevelSpreadCall(String name, HirCall expr, HirFunction hirFunc,
                                         MirBuilder builder, SourceLocation loc) {
        int paramCount = hirFunc.getParams().size();
        List<Integer> expandedArgs = new ArrayList<>();
        for (int i = 0; i < expr.getArgs().size(); i++) {
            int argVal = lowerExpr(expr.getArgs().get(i), builder);
            if (expr.isSpread(i)) {
                // spread 参数: 从列表中按索引提取各元素
                int remaining = paramCount - expandedArgs.size() - (expr.getArgs().size() - 1 - i);
                for (int j = 0; j < remaining; j++) {
                    int idx = builder.emitConstInt(j, loc);
                    String getExtra = "com/novalang/runtime/NovaCollections|getIndex|(Ljava/lang/Object;I)Ljava/lang/Object;";
                    expandedArgs.add(builder.emitInvokeStatic(getExtra, new int[]{argVal, idx},
                            MirType.ofObject("java/lang/Object"), loc));
                }
            } else {
                expandedArgs.add(argVal);
            }
        }
        int[] args = new int[expandedArgs.size()];
        for (int i = 0; i < args.length; i++) args[i] = expandedArgs.get(i);
        String desc = topLevelFuncDescs.get(name);
        if (desc == null) desc = MethodDescriptor.allObjectDesc(args.length);
        String extra = moduleClassName + "|" + name + "|" + desc;
        String retDescStr = desc.substring(desc.indexOf(')') + 1);
        MirType retType = descriptorToMirType(retDescStr);
        return builder.emitInvokeStatic(extra, args, retType, loc);
    }

    private boolean hasVarargParam(HirFunction func) {
        List<HirParam> params = func.getParams();
        return !params.isEmpty() && params.get(params.size() - 1).isVararg();
    }

    /**
     * vararg 调用: sum(1, 2, 3) → 前 N-1 个参数正常传递，vararg 部分打包为 ArrayList
     */
    private int lowerTopLevelVarargCall(String name, HirCall expr, HirFunction hirFunc,
                                         MirBuilder builder, SourceLocation loc) {
        List<HirParam> params = hirFunc.getParams();
        int fixedCount = params.size() - 1; // vararg 前的固定参数数量
        List<Expression> callArgs = expr.getArgs();

        // 固定参数
        List<Integer> argLocals = new ArrayList<>();
        for (int i = 0; i < fixedCount && i < callArgs.size(); i++) {
            argLocals.add(lowerExpr(callArgs.get(i), builder));
        }

        // vararg 参数: 打包为 ArrayList
        int listLocal = builder.emitNewObject("java/util/ArrayList", new int[0], loc);
        for (int i = fixedCount; i < callArgs.size(); i++) {
            int elem = lowerExpr(callArgs.get(i), builder);
            builder.emitInvokeVirtualDesc(listLocal, "add", new int[]{elem},
                    "java/util/ArrayList", "(Ljava/lang/Object;)Z",
                    MirType.ofBoolean(), loc);
        }
        argLocals.add(listLocal);

        int[] args = new int[argLocals.size()];
        for (int i = 0; i < args.length; i++) args[i] = argLocals.get(i);

        String desc = topLevelFuncDescs.get(name);
        if (desc == null) desc = MethodDescriptor.allObjectDesc(args.length);
        String extra = moduleClassName + "|" + name + "|" + desc;
        String retDescStr = desc.substring(desc.indexOf(')') + 1);
        MirType retType = descriptorToMirType(retDescStr);
        return builder.emitInvokeStatic(extra, args, retType, loc);
    }

    /**
     * Java 静态方法调用（通过 import java）→ 反射查找方法签名后 INVOKESTATIC
     */
    private int lowerJavaStaticCall(String javaClass, String methodName,
                                     HirCall expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();
        int[] args = lowerArgs(expr.getArgs(), builder);
        // 通过反射查找方法签名
        Class<?> cls = resolveJavaClass(javaClass);
        if (cls != null) {
            Class<?>[] argTypes = inferJavaArgTypes(args, builder);
            java.lang.reflect.Method found = findJavaStaticMethod(cls, methodName, argTypes);
            if (found != null && !found.isVarArgs()) {
                String desc = buildJavaMethodDescriptor(found);
                String retDesc = desc.substring(desc.indexOf(')') + 1);
                MirType retType = descriptorToMirType(retDesc);
                String extra = javaClass + "|" + methodName + "|" + desc;
                if (cls.isInterface()) {
                    extra += "|interface";
                }
                int invocation = builder.emitInvokeStatic(extra, args, retType, loc);
                if (retType.getKind() == MirType.Kind.VOID) {
                    return builder.emitConstNull(loc);
                }
                return invocation;
            }
            java.lang.reflect.Method companionMethod = findJavaCompanionMethod(
                    cls, methodName, args, builder);
            if (companionMethod != null && !companionMethod.isVarArgs()) {
                return lowerJavaCompanionMethodCall(javaClass, cls, companionMethod,
                        args, builder, loc);
            }
        }
        // 编译期不可见或只能匹配到 varargs 时，交由运行时按真实类加载器和参数重载分派。
        String className = javaClass.replace('/', '.');
        String extra = "$JavaStaticImport|" + className + "|" + methodName;
        return builder.emitInvokeStatic(extra, args,
                MirType.ofObject("java/lang/Object"), loc);
    }

    private java.lang.reflect.Method findJavaStaticMethod(Class<?> cls, String name, Class<?>[] argTypes) {
        List<java.lang.reflect.Method> candidates = new ArrayList<>();
        int applicableArityCount = 0;
        for (java.lang.reflect.Method m : cls.getMethods()) {
            if (!m.getName().equals(name) || !java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            candidates.add(m);
            if (m.isVarArgs() ? argTypes.length >= m.getParameterCount() - 1
                    : argTypes.length == m.getParameterCount()) {
                applicableArityCount++;
            }
        }
        // Object 表示实参的编译期类型未知，不是运行时一定为 Object。
        // 多个重载仍可能匹配时，使用现有静态分派按真实值选择，不能硬编码 String 等签名。
        if (applicableArityCount > 1) {
            for (Class<?> argType : argTypes) {
                if (argType == Object.class) {
                    return null;
                }
            }
        }
        return JavaOverloadResolver.selectBestMethod(candidates, true, argTypes);
    }

    private Class<?>[] inferJavaArgTypes(int[] args, MirBuilder builder) {
        Class<?>[] argTypes = new Class<?>[args.length];
        List<MirLocal> locals = builder.getFunction().getLocals();
        for (int i = 0; i < args.length; i++) {
            MirType type = args[i] >= 0 && args[i] < locals.size()
                    ? locals.get(args[i]).getType() : MirType.ofObject("java/lang/Object");
            argTypes[i] = mirTypeToJavaClass(type);
        }
        return argTypes;
    }

    private Class<?> mirTypeToJavaClass(MirType type) {
        switch (type.getKind()) {
            case INT: return int.class;
            case LONG: return long.class;
            case DOUBLE: return double.class;
            case FLOAT: return float.class;
            case BOOLEAN: return boolean.class;
            case CHAR: return char.class;
            case OBJECT:
                if (type.getClassName() != null) {
                    if (unemittedNovaTypeNames.contains(type.getClassName())) {
                        List<String> declaredInterfaces = classInterfaceMap.get(type.getClassName());
                        if (declaredInterfaces != null) {
                            for (String interfaceName : declaredInterfaces) {
                                if (interfaceName.matches("com/novalang/runtime/Function[0-8]")) {
                                    Class<?> functionType = resolveJavaClass(interfaceName);
                                    if (functionType != null) {
                                        return functionType;
                                    }
                                }
                            }
                        }
                        // 函数引用和捕获 lambda 已声明 FunctionN；保留参数数量用于 Java
                        // 重载选择，不能擦除成 Object 后适配到其他参数数量的接口。
                        for (MirClass generated : additionalClasses) {
                            if (!generated.getName().equals(type.getClassName())) {
                                continue;
                            }
                            for (String interfaceName : generated.getInterfaces()) {
                                if (interfaceName.matches("com/novalang/runtime/Function[0-8]")) {
                                    Class<?> functionType = resolveJavaClass(interfaceName);
                                    if (functionType != null) {
                                        return functionType;
                                    }
                                }
                            }
                        }
                        return Object.class;
                    }
                    Class<?> resolved = resolveJavaClass(type.getClassName());
                    if (resolved != null) {
                        return resolved;
                    }
                }
                return Object.class;
            default: return Object.class;
        }
    }

    private String buildJavaMethodDescriptor(java.lang.reflect.Method m) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> p : m.getParameterTypes()) {
            sb.append(classToDescriptor(p));
        }
        sb.append(")");
        sb.append(classToDescriptor(m.getReturnType()));
        return sb.toString();
    }

    private String classToDescriptor(Class<?> cls) {
        if (cls == void.class) return "V";
        if (cls == int.class) return "I";
        if (cls == long.class) return "J";
        if (cls == double.class) return "D";
        if (cls == float.class) return "F";
        if (cls == boolean.class) return "Z";
        if (cls == byte.class) return "B";
        if (cls == char.class) return "C";
        if (cls == short.class) return "S";
        if (cls.isArray()) return "[" + classToDescriptor(cls.getComponentType());
        return "L" + cls.getName().replace('.', '/') + ";";
    }

    /**
     * 方法调用 target.method(args) → INVOKE_VIRTUAL / INVOKESTATIC
     */
    private int lowerMethodCall(MemberExpr fieldAccess, HirCall expr, MirBuilder builder) {
        {
            long staticStart = NovaCompileProfile.start();
            int r = tryStaticOrImportMethodCall(fieldAccess, expr, builder);
            NovaCompileProfile.add("hir-to-mir.call.static-import", staticStart);
            if (r >= 0) return r;
        }
        SourceLocation loc = expr.getLocation();
        int target = lowerExpr(fieldAccess.getTarget(), builder);
        String methodName = resolveMethodAlias(fieldAccess.getMember());
        // 类方法默认参数: 省略尾部默认值且没有精确元数入口时，用 null 占位交由被调方兜底
        List<Expression> effectiveMethodArgs = expr.getArgs();
        MirType targetType = target >= 0 && target < builder.getFunction().getLocals().size()
                ? builder.getFunction().getLocals().get(target).getType()
                : MirType.ofObject("java/lang/Object");
        if (targetType.getKind() == MirType.Kind.OBJECT && targetType.getClassName() != null) {
            String tOwner = targetType.getClassName();
            String methodDesc = lookupNovaMethodDescInherited(tOwner, methodName);
            if (methodDesc != null) {
                // 计算描述符中的参数数量
                int expectedArgs = countDescParams(methodDesc);
                // 存在与实参个数相同的入口（含默认参数桥接入口）时按实际实参调用，默认值由被调方入口物化；
                // 跨 Workspace 拿不到该入口时才补 null，沿用被调方的 null 兜底
                if (effectiveMethodArgs.size() < expectedArgs
                        && findExactArityDescriptor(tOwner, methodName, effectiveMethodArgs.size()) == null) {
                    List<Expression> filled = new ArrayList<>(effectiveMethodArgs);
                    for (int i = filled.size(); i < expectedArgs; i++) {
                        filled.add(new Literal(loc, null, Literal.LiteralKind.NULL));
                    }
                    effectiveMethodArgs = filled;
                }
            }
        }
        int[] args = lowerArgs(effectiveMethodArgs, builder);
        { int r = tryLocalVarFunctionCall(target, methodName, args, builder, loc); if (r >= 0) return r; }
        // super.method() 调用：标记 owner 为 "$super$" 以便 MirInterpreter 分派到父类
        if (fieldAccess.getTarget() instanceof ThisExpr
                && ((ThisExpr) fieldAccess.getTarget()).isSuper()) {
            String superOwner = "$super$";
            String parentName = null;
            if (currentEnclosingClassName != null) {
                parentName = classSuperClass.get(currentEnclosingClassName);
                if (parentName != null) superOwner = "$super$" + parentName;
            }
            MirType returnType = MirType.ofObject("java/lang/Object");
            if (parentName != null) {
                String parentDesc = lookupNovaMethodDesc(parentName, methodName, args.length);
                returnType = inferNovaMethodReturnType(parentName, methodName, parentDesc);
            }
            return builder.emitInvokeVirtualDesc(target, methodName, args,
                    superOwner, MethodDescriptor.allObjectDesc(args.length),
                    returnType, loc);
        }
        { int r = lowerDataCopyCall(target, methodName, args, expr, builder, loc); if (r >= 0) return r; }
        { int r = tryComponentNCall(target, methodName, args, builder, loc); if (r >= 0) return r; }
        long standardStart = NovaCompileProfile.start();
        int standardResult = lowerStandardMethodCall(target, methodName, args, expr.getArgs(), builder, loc);
        NovaCompileProfile.add("hir-to-mir.call.standard", standardStart);
        return standardResult;
    }

    /**
     * 解析类构造器调用的实参列表，支持位置参数、命名参数、默认参数以及次级构造器重载。
     */
    private List<Expression> resolveConstructorCallArgs(String classInternalName, HirCall expr) {
        List<HirFunction> ctors = classAllConstructorDecls.get(classInternalName);
        if (ctors == null || ctors.isEmpty()) {
            HirFunction primaryCtor = classConstructorDecls.get(classInternalName);
            if (primaryCtor == null) {
                return expr.getArgs();
            }
            ctors = Collections.singletonList(primaryCtor);
        }

        List<Expression> positionalArgs = expr.getArgs();
        Map<String, Expression> namedArgs = expr.getNamedArgs();
        boolean hasNamed = namedArgs != null && !namedArgs.isEmpty();

        if (hasNamed) {
            // 1. 优先匹配：位置参数不越界、命名参数命中剩余形参、其余省略形参均有默认值
            for (HirFunction ctor : ctors) {
                if (matchesNamedConstructorCall(ctor, positionalArgs, namedArgs, true)) {
                    return mergeArgsWithDefaults(expr, ctor);
                }
            }
            // 2. 次优匹配：形参表包含所有命名参数键
            for (HirFunction ctor : ctors) {
                if (matchesNamedConstructorCall(ctor, positionalArgs, namedArgs, false)) {
                    return mergeArgsWithDefaults(expr, ctor);
                }
            }
            return mergeArgsWithDefaults(expr, ctors.get(0));
        }

        // 无命名参数：存在精确参数个数匹配的构造器时，按位置参数直调（保护次级构造器重载）
        for (HirFunction ctor : ctors) {
            if (ctor.getParams().size() == positionalArgs.size()) {
                return positionalArgs;
            }
        }
        // 否则选择尾部剩余形参全部带默认值的构造器补齐默认值
        for (HirFunction ctor : ctors) {
            List<HirParam> params = ctor.getParams();
            if (positionalArgs.size() < params.size() && allRemainingHaveDefaults(params, positionalArgs.size())) {
                return mergeArgsWithDefaults(expr, ctor);
            }
        }
        return positionalArgs;
    }

    private boolean matchesNamedConstructorCall(HirFunction ctor, List<Expression> positionalArgs,
                                                Map<String, Expression> namedArgs,
                                                boolean requireDefaultsForOmitted) {
        List<HirParam> params = ctor.getParams();
        if (positionalArgs.size() > params.size()) {
            return false;
        }
        Set<String> covered = new HashSet<>();
        for (int i = 0; i < positionalArgs.size(); i++) {
            covered.add(params.get(i).getName());
        }
        for (String key : namedArgs.keySet()) {
            int idx = findParamIndex(params, key);
            if (idx < 0) {
                return false;
            }
            if (requireDefaultsForOmitted && idx < positionalArgs.size()) {
                return false;
            }
            covered.add(key);
        }
        if (requireDefaultsForOmitted) {
            for (HirParam param : params) {
                if (!covered.contains(param.getName()) && !param.hasDefaultValue()) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean allRemainingHaveDefaults(List<HirParam> params, int startIndex) {
        for (int i = startIndex; i < params.size(); i++) {
            if (!params.get(i).hasDefaultValue()) {
                return false;
            }
        }
        return true;
    }

    private int findParamIndex(List<HirParam> params, String paramName) {
        for (int i = 0; i < params.size(); i++) {
            if (paramName.equals(params.get(i).getName())) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 合并位置参数 + 命名参数 + 默认值，返回完整的参数列表。
     * 支持: fun greet(name: String = "world") → greet() / greet("Nova") / greet(name = "Nova")
     */
    private List<Expression> mergeArgsWithDefaults(HirCall expr, HirFunction hirFunc) {
        List<Expression> positionalArgs = expr.getArgs();
        Map<String, Expression> namedArgs = expr.getNamedArgs();
        if (hirFunc == null) return positionalArgs;

        List<HirParam> params = hirFunc.getParams();
        // 无命名参数且参数已满 → 直接返回
        if ((namedArgs == null || namedArgs.isEmpty()) && positionalArgs.size() >= params.size()) {
            return positionalArgs;
        }

        List<Expression> result = new ArrayList<>(params.size());
        for (int i = 0; i < params.size(); i++) {
            String paramName = params.get(i).getName();
            if (namedArgs != null && namedArgs.containsKey(paramName)) {
                // 命名参数优先
                result.add(namedArgs.get(paramName));
            } else if (i < positionalArgs.size()) {
                // 位置参数
                result.add(positionalArgs.get(i));
            } else if (params.get(i).hasDefaultValue()) {
                // 默认值
                result.add(params.get(i).getDefaultValue());
            } else {
                // 缺少参数 → 用 null 占位（运行时报错）
                result.add(new Literal(expr.getLocation(), null, Literal.LiteralKind.NULL));
            }
        }
        return result;
    }

    private int[] lowerArgs(List<Expression> argExprs, MirBuilder builder) {
        boolean profileTop = NovaCompileProfile.enabled() && argumentProfileDepth == 0;
        long profileStart = profileTop ? NovaCompileProfile.start() : 0L;
        argumentProfileDepth++;
        try {
            return lowerArgsImpl(argExprs, builder);
        } finally {
            argumentProfileDepth--;
            if (profileTop) {
                NovaCompileProfile.add("hir-to-mir.call.args", profileStart);
            }
        }
    }

    private int[] lowerArgsImpl(List<Expression> argExprs, MirBuilder builder) {
        int[] args = new int[argExprs.size()];
        for (int i = 0; i < args.length; i++) args[i] = lowerExpr(argExprs.get(i), builder);
        return args;
    }

    /** 类名/object/Java import/限定Java类名 静态方法调用。返回 -1 表示不匹配 */
    private int tryStaticOrImportMethodCall(MemberExpr fieldAccess, HirCall expr, MirBuilder builder) {
        NestedJavaClassPath nestedPath = resolveNestedJavaClassPath(fieldAccess);
        if (nestedPath != null && nestedPath.memberName != null) {
            return lowerJavaStaticCall(
                    nestedPath.owner.getName().replace('.', '/'), nestedPath.memberName, expr, builder);
        }
        // 检查是否为类名上的方法调用
        if (fieldAccess.getTarget() instanceof Identifier) {
            String targetName = ((Identifier) fieldAccess.getTarget()).getName();
            String targetInternalName = resolveKnownNovaClassInternalName(targetName);
            if (targetInternalName != null) {
                if (objectNames.contains(targetInternalName)) {
                    // object 单例：GETSTATIC INSTANCE + INVOKEVIRTUAL
                    return lowerObjectMethodCall(targetInternalName, fieldAccess.getMember(), expr, builder);
                }
                return lowerStaticMethodCall(targetInternalName, fieldAccess.getMember(), expr, builder);
            }
            // Java import 的静态方法调用（如 System.currentTimeMillis()）
            String javaClass = javaImports.get(targetName);
            if (javaClass != null) {
                return lowerJavaStaticCall(javaClass, fieldAccess.getMember(), expr, builder);
            }
            // javaClass() 常量传播（仅字段访问在 lowerFieldAccess 中处理）
            // 方法调用不做传播，因为 SAM 适配需要 invokedynamic 路径
            // Java.type("className") → fall through 到通用方法调用路径，运行时处理
            // 安全策略检查在 VirtualMethodDispatcher / NovaDynamic 中统一生效
        }

        // 限定 Java 类名的静态方法调用: java.lang.Math.max(a, b)
        if (!(fieldAccess.getTarget() instanceof Identifier)) {
            String targetQualifiedName = extractQualifiedName(fieldAccess.getTarget());
            if (targetQualifiedName != null) {
                Class<?> cls = resolveJavaClass(targetQualifiedName);
                if (cls != null) {
                    String internalName = targetQualifiedName.replace('.', '/');
                    return lowerJavaStaticCall(internalName, fieldAccess.getMember(), expr, builder);
                }
            }
        }

        return -1;
    }

    /** 局部变量函数调用: receiver.block(args) → $ScopeCall。返回 -1 表示不匹配 */
    private int tryLocalVarFunctionCall(int target, String methodName, int[] args,
                                        MirBuilder builder, SourceLocation loc) {
        int methodLocalIdx = resolveVisibleLocal(methodName, builder);
        if (methodLocalIdx >= 0 && isScopeCallableLocal(builder, methodLocalIdx)) {
            // 检查 receiver 类型是否有同名方法 → 方法优先
            MirType tgtType = target >= 0 && target < builder.getFunction().getLocals().size()
                    ? builder.getFunction().getLocals().get(target).getType() : null;
            String tgtOwner = tgtType != null && tgtType.getKind() == MirType.Kind.OBJECT
                    && tgtType.getClassName() != null ? tgtType.getClassName() : null;
            boolean receiverHasMethod = hasKnownReceiverMethod(tgtOwner, methodName, args.length);
            if (!receiverHasMethod) {
                int[] allOps = new int[2 + args.length];
                allOps[0] = methodLocalIdx;
                allOps[1] = target;
                System.arraycopy(args, 0, allOps, 2, args.length);
                return builder.emitInvokeStatic("$ScopeCall", allOps,
                        MirType.ofObject("java/lang/Object"), loc);
            }
        }
        return -1;
    }

    private boolean hasKnownReceiverMethod(String owner, String methodName, int argumentCount) {
        if (hasJavaTypesExtension(methodName, argumentCount)) {
            return true;
        }
        if (owner == null) {
            return false;
        }
        if (lookupNovaMethodDescInherited(owner, methodName) != null) {
            return true;
        }
        Class<?> receiverClass = resolveJavaClass(owner);
        if (receiverClass != null && findJavaMethod(receiverClass, methodName, argumentCount) != null) {
            return true;
        }
        return false;
    }

    private boolean hasJavaTypesExtension(String methodName, int argumentCount) {
        for (JavaExtensionDescriptor extension : javaExtensions) {
            if (!methodName.equals(extension.getFunction().getName())) {
                continue;
            }
            if (extension.getFunction().getParameters().size() == argumentCount) {
                return true;
            }
        }
        return false;
    }

    private boolean hasJavaTypesExtensionForReceiver(String owner, String methodName, int argumentCount) {
        Class<?> receiverClass = resolveJavaReceiverClass(owner);
        if (receiverClass == null) {
            return false;
        }
        for (JavaExtensionDescriptor extension : javaExtensions) {
            JavaFunctionDescriptor function = extension.getFunction();
            if (methodName.equals(function.getName())
                    && function.getParameters().size() == argumentCount
                    && extension.getTargetType().isAssignableFrom(receiverClass)) {
                return true;
            }
        }
        return false;
    }

    private Class<?> resolveJavaReceiverClass(String owner) {
        String current = owner;
        Set<String> visited = new HashSet<String>();
        while (current != null && visited.add(current)) {
            Class<?> receiverClass = resolveJavaClass(current);
            if (receiverClass != null) {
                return receiverClass;
            }
            String superName = classSuperClass.get(current);
            if (superName == null) {
                superName = javaSuperClassNames.get(current);
            }
            current = superName;
        }
        return null;
    }

    /** 标记能以 receiver.block() 形式调用的局部函数或函数类型参数。 */
    private void markScopeCallableLocal(MirBuilder builder, int localIndex) {
        MirFunction function = builder.getFunction();
        Set<Integer> locals = scopeCallableLocals.get(function);
        if (locals == null) {
            locals = new HashSet<Integer>();
            scopeCallableLocals.put(function, locals);
        }
        locals.add(localIndex);
    }

    /** 仅函数类型局部变量可以触发接收者 lambda 的 $ScopeCall 降级。 */
    private boolean isScopeCallableLocal(MirBuilder builder, int localIndex) {
        Set<Integer> locals = scopeCallableLocals.get(builder.getFunction());
        return locals != null && locals.contains(localIndex);
    }

    /** data class copy() 命名参数处理。返回 -1 表示不匹配 */
    private int lowerDataCopyCall(int target, String methodName, int[] args,
                                  HirCall expr, MirBuilder builder, SourceLocation loc) {
        // data class copy() 命名参数处理：a.copy(qty = 10)
        if ("copy".equals(methodName) && expr.hasNamedArgs()) {
            MirType targetType = target >= 0 && target < builder.getFunction().getLocals().size()
                    ? builder.getFunction().getLocals().get(target).getType() : null;
            String owner = targetType != null && targetType.getKind() == MirType.Kind.OBJECT
                    ? targetType.getClassName() : null;
            if (owner != null && isDataClass(owner)) {
                HirFunction ctor = classConstructorDecls.get(owner);
                if (ctor != null) {
                    Map<String, Expression> named = expr.getNamedArgs();
                    int[] copyArgs = new int[ctor.getParams().size()];
                    for (int i = 0; i < ctor.getParams().size(); i++) {
                        String paramName = ctor.getParams().get(i).getName();
                        if (named.containsKey(paramName)) {
                            copyArgs[i] = lowerExpr(named.get(paramName), builder);
                        } else {
                            // 从 receiver 获取当前字段值
                            copyArgs[i] = builder.emitGetField(target, paramName,
                                    MirType.ofObject("java/lang/Object"), loc);
                        }
                    }
                    String desc = MethodDescriptor.allObjectDesc(copyArgs.length);
                    return builder.emitInvokeVirtualDesc(target, "copy", copyArgs,
                            owner, desc, MirType.ofObject(owner), loc);
                }
            }
        }

        // 通用命名参数 fallback：编码命名参数名到 extra，运行时由 MirInterpreter 解析
        if (expr.hasNamedArgs()) {
            Map<String, Expression> named = expr.getNamedArgs();
            int[] namedVals = new int[named.size()];
            StringBuilder nameList = new StringBuilder();
            int idx = 0;
            for (Map.Entry<String, Expression> e : named.entrySet()) {
                if (idx > 0) nameList.append(",");
                nameList.append(e.getKey());
                namedVals[idx++] = lowerExpr(e.getValue(), builder);
            }
            int[] allArgs = new int[args.length + namedVals.length];
            System.arraycopy(args, 0, allArgs, 0, args.length);
            System.arraycopy(namedVals, 0, allArgs, args.length, namedVals.length);
            // extra 格式: "methodName;named:positionalCount:key1,key2"
            String extra = methodName + ";named:" + args.length + ":" + nameList;
            return builder.emitInvokeVirtual(target, extra, allArgs,
                    MirType.ofObject("java/lang/Object"), loc);
        }

        return -1;
    }

    /** componentN() 解构辅助。返回 -1 表示不匹配 */
    private int tryComponentNCall(int target, String methodName, int[] args,
                                  MirBuilder builder, SourceLocation loc) {
        if (args.length == 0 && methodName.startsWith("component") && methodName.length() > 9) {
            try {
                int n = Integer.parseInt(methodName.substring(9));
                if (n >= 1) {
                    // 推断 target 类型：如果是已知 Nova 类，走正常方法调用（@data 类自带 componentN）
                    MirType targetType = target >= 0 && target < builder.getFunction().getLocals().size()
                            ? builder.getFunction().getLocals().get(target).getType() : null;
                    String owner = targetType != null && targetType.getKind() == MirType.Kind.OBJECT
                            ? targetType.getClassName() : null;
                    if (owner == null || !classNames.contains(owner)) {
                        int nConst = builder.emitConstInt(n, loc);
                        return builder.emitInvokeStatic(
                                "com/novalang/runtime/NovaCollections|componentN|(Ljava/lang/Object;I)Ljava/lang/Object;",
                                new int[]{target, nConst}, MirType.ofObject("java/lang/Object"), loc);
                    }
                }
            } catch (NumberFormatException ignored) {
                // 不是 componentN 模式，走正常方法调用
            }
        }
        return -1;
    }

    /** 标准方法调用: Java反射/Stdlib/集合HOF/扩展/接口默认/虚调用 */
    private int lowerStandardMethodCall(int target, String methodName, int[] args,
                                        List<Expression> sourceArgs,
                                        MirBuilder builder, SourceLocation loc) {
        // 推断 owner 从 target 的类型
        MirType targetType = target >= 0 && target < builder.getFunction().getLocals().size()
                ? builder.getFunction().getLocals().get(target).getType()
                : MirType.ofObject("java/lang/Object");
        String owner;
        if (targetType.getKind() == MirType.Kind.OBJECT && targetType.getClassName() != null) {
            owner = targetType.getClassName();
        } else {
            owner = primitiveToBoxedOwner(targetType);
        }

        // 标准 Java 方法使用标准签名
        String desc;
        MirType returnType;
        MethodSemantics.IntrinsicVirtualMethod intrinsic =
                MethodSemantics.resolveIntrinsicVirtual(methodName, args.length);
        if (intrinsic != null) {
            desc = intrinsic.getDescriptor();
            returnType = descriptorToMirType(desc.substring(desc.indexOf(')') + 1));
        } else {
            // StdlibRegistry 扩展方法路由（优先于 Java 反射，避免 String.lines 等被 Java 方法截获）
            Class<?> ownerClass = isKnownNovaType(owner) ? null : resolveJavaClass(owner);
            {
                StdlibRegistry.ExtensionMethodInfo stdlibExt = ownerClass != null
                        ? StdlibMethodResolver.resolveByClass(ownerClass, methodName, args.length)
                        : StdlibMethodResolver.resolveByOwner(owner, methodName, args.length);
                if (stdlibExt != null) {
                    return emitStdlibExtensionCall(target, stdlibExt, args, builder, loc);
                }
            }
            // 尝试 Java 反射解析方法描述符
            java.lang.reflect.Method javaMethod = ownerClass != null
                    ? findJavaInstanceMethod(ownerClass, methodName, args, builder) : null;
            if (javaMethod != null) {
                if (javaMethod.isVarArgs() && !hasExplicitVarargsArray(javaMethod, args, builder)) {
                    // 展开的可变参数使用现有 MethodHandle collector 分派；不能把单个元素
                    // 直接 CHECKCAST 成 JVM 签名末尾的数组。已匹配的显式数组仍直接调用。
                    return emitDynamicInvoke(target, methodName, args, builder, loc);
                }
                desc = buildJavaMethodDesc(javaMethod);
                returnType = javaReturnTypeToMir(javaMethod.getReturnType());
                boolean isInterface = ownerClass.isInterface();
                if (isInterface) {
                    int invocation = builder.emitInvokeInterfaceDesc(target, methodName, args,
                            owner, desc, returnType, loc);
                    if (returnType.getKind() == MirType.Kind.VOID) {
                        return builder.emitConstNull(loc);
                    }
                    return invocation;
                }
                int invocation = builder.emitInvokeVirtualDesc(target, methodName, args,
                        owner, desc, returnType, loc);
                if (returnType.getKind() == MirType.Kind.VOID) {
                    return builder.emitConstNull(loc);
                }
                return invocation;
            }
            // 集合高阶函数路由: list.filter/map/forEach → INVOKESTATIC CollectionOps
            // （Java 反射未找到方法时才走此路径）
            if (isCollectionHOF(methodName, args.length)) {
                return emitCollectionOpsCall(target, methodName, args, builder, loc);
            }
            // 扩展函数路由: i.double() → INVOKESTATIC Bench.double(i)
            if (extensionMethods.containsKey(methodName)) {
                return emitExtensionCall(target, methodName, args, builder, loc);
            }
            // 作用域函数路由: obj.let/also/run/apply/takeIf/takeUnless → INVOKESTATIC NovaScopeFunctions
            // 仅当方法未在 Nova 类继承链中注册时才路由（避免拦截用户自定义同名方法）
            if (isScopeFunctionSyntax(methodName, sourceArgs)
                    && lookupNovaMethodDescInherited(owner, methodName) == null) {
                return emitScopeFunctionCall(target, methodName, args, builder, loc);
            }
            // 显式导入、但仅对脚本 ClassLoader 可见的 Java 类无法在编译期反射方法签名。
            // 此时不能伪造返回 Object 的 invokevirtual 描述符，否则原始类型返回值会触发
            // NoSuchMethodError；应保留 Java 对象类型，并交由运行时按真实方法签名分派。
            if (ownerClass == null && javaImports.containsValue(owner)) {
                return emitDynamicInvoke(target, methodName, args, builder, loc);
            }
            // Java 类上方法未找到 → 回退动态分派（运行时扩展方法等）
            if (ownerClass != null && lookupNovaMethodDescInherited(owner, methodName) == null) {
                return emitDynamicInvoke(target, methodName, args, builder, loc);
            }
            // 字段调用: 字段存储的 lambda/函数 → GETFIELD + INVOKEINTERFACE FunctionN.invoke
            Set<String> ownerFields = classFieldNames.get(owner);
            Map<String, String> ownerMethodDescs = novaMethodDescs.get(owner);
            if (ownerFields != null && ownerFields.contains(methodName)
                    && (ownerMethodDescs == null || !ownerMethodDescs.containsKey(methodName))) {
                int fieldVal = builder.emitGetField(target, methodName,
                        MirType.ofObject("java/lang/Object"), loc);
                String funcInterface;
                switch (args.length) {
                    case 0:  funcInterface = "com/novalang/runtime/Function0"; break;
                    case 1:  funcInterface = "com/novalang/runtime/Function1"; break;
                    case 2:  funcInterface = "com/novalang/runtime/Function2"; break;
                    case 3:  funcInterface = "com/novalang/runtime/Function3"; break;
                    default:
                        return emitLambdaInvokerCall(fieldVal, args, builder, loc);
                }
                String funcDesc = MethodDescriptor.allObjectDesc(args.length);
                return builder.emitInvokeInterfaceDesc(fieldVal, "invoke", args,
                        funcInterface, funcDesc,
                        MirType.ofObject("java/lang/Object"), loc);
            }
            // 尝试 Nova 类/接口方法描述符注册表（沿继承链查找），并按实参个数校正到精确元数入口
            desc = ensureDescriptorArity(owner, methodName,
                    lookupNovaMethodDesc(owner, methodName, args, builder), args.length);
            returnType = inferNovaMethodReturnType(owner, methodName, desc);
            MirType compilerGeneratedReturnType = inferCompilerGeneratedMethodReturnType(
                    owner, methodName, args.length);
            if (compilerGeneratedReturnType != null) {
                returnType = compilerGeneratedReturnType;
            }
        }

        // Nova 接口 → INVOKEINTERFACE
        if (interfaceNames.contains(owner)) {
            return builder.emitInvokeInterfaceDesc(target, methodName, args,
                    owner, desc, returnType, loc);
        }
        // 接口默认方法: 方法未在类自身找到，检查其接口
        {
            Map<String, String> ownerDescs = novaMethodDescs.get(owner);
            boolean methodInOwn = ownerDescs != null && ownerDescs.containsKey(methodName);
            if (!methodInOwn) {
                // 沿继承链查找是否在祖先类中定义
                String ancestor = classSuperClass.get(owner);
                while (ancestor != null && !methodInOwn) {
                    Map<String, String> ad = novaMethodDescs.get(ancestor);
                    if (ad != null && ad.containsKey(methodName)) methodInOwn = true;
                    ancestor = classSuperClass.get(ancestor);
                }
            }
            if (!methodInOwn) {
                String ifaceOwner = findMethodInInterfaces(owner, methodName);
                if (ifaceOwner != null) {
                    desc = ensureDescriptorArity(ifaceOwner, methodName,
                            lookupNovaMethodDesc(ifaceOwner, methodName, args.length), args.length);
                    returnType = inferNovaMethodReturnType(ifaceOwner, methodName, desc);
                    return builder.emitInvokeInterfaceDesc(target, methodName, args,
                            ifaceOwner, desc, returnType, loc);
                }
            }
        }

        // owner 为 java/lang/Object 且不是已知 Nova 类方法 → 动态分派
        if ("java/lang/Object".equals(owner)) {
            return emitDynamicInvoke(target, methodName, args, builder, loc);
        }

        return builder.emitInvokeVirtualDesc(target, methodName, args,
                owner, desc, returnType, loc);
    }

    /**
     * 未知类型对象的动态方法调用。
     * <ul>
     *   <li>MirInterpreter：executeInvokeDynamic → bootstrapInvoke 分派</li>
     *   <li>编译模式：INVOKE_DYNAMIC（通过 NovaBootstrap 的 CallSite 分派）</li>
     * </ul>
     */
    private int emitDynamicInvoke(int target, String methodName, int[] args,
                                  MirBuilder builder, SourceLocation loc) {
        // 统一生成 INVOKE_DYNAMIC（MirInterpreter 通过 executeInvokeDynamic 分派，MirCodeGenerator 生成 invokedynamic 字节码）
        int[] allOps = new int[args.length + 1];
        allOps[0] = target;
        System.arraycopy(args, 0, allOps, 1, args.length);

        StringBuilder descBuilder = new StringBuilder("(");
        for (int i = 0; i <= args.length; i++) {
            descBuilder.append("Ljava/lang/Object;");
        }
        descBuilder.append(")Ljava/lang/Object;");

        InvokeDynamicInfo info = new InvokeDynamicInfo(
                methodName,
                "com/novalang/runtime/NovaBootstrap",
                "bootstrapInvoke",
                descBuilder.toString()
        );

        return builder.emitInvokeDynamic(info, allOps,
                MirType.ofObject("java/lang/Object"), loc);
    }

    /**
     * 类名上的静态方法调用（如 Config.builder()）→ INVOKESTATIC
     */
    private int lowerStaticMethodCall(String className, String methodName,
                                       HirCall expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();
        int[] args = lowerArgs(expr.getArgs(), builder);
        Map<String, String> classDescs = novaMethodDescs.get(className);
        String desc;
        if (classDescs != null && classDescs.containsKey(methodName)) {
            desc = classDescs.get(methodName);
        } else {
            desc = MethodDescriptor.allObjectDesc(args.length);
        }
        // 省略尾部默认值的静态调用改走精确元数入口（伴生对象方法的桥接入口同样静态）
        desc = ensureDescriptorArity(className, methodName, desc, args.length);
        String extra = className + "|" + methodName + "|" + desc;

        // 推断返回类型
        MirType returnType = inferNovaMethodReturnType(className, methodName, desc);
        if ("builder".equals(methodName)) {
            returnType = MirType.ofObject(className + "$Builder");
        }

        return builder.emitInvokeStatic(extra, args, returnType, loc);
    }

    /**
     * object 单例方法调用：GETSTATIC INSTANCE + INVOKEVIRTUAL
     */
    private int lowerObjectMethodCall(String className, String methodName,
                                       HirCall expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();
        // GETSTATIC className.INSTANCE
        int instance = builder.emitGetStatic(className, "INSTANCE",
                "L" + className + ";", MirType.ofObject(className), loc);
        int[] args = lowerArgs(expr.getArgs(), builder);
        // 查找方法描述符
        Map<String, String> classDescs = novaMethodDescs.get(className);
        String desc;
        if (classDescs != null && classDescs.containsKey(methodName)) {
            desc = classDescs.get(methodName);
        } else {
            desc = MethodDescriptor.allObjectDesc(args.length);
        }
        // 省略尾部默认值的单例调用改走精确元数入口
        desc = ensureDescriptorArity(className, methodName, desc, args.length);
        MirType returnType = inferNovaMethodReturnType(className, methodName, desc);
        return builder.emitInvokeVirtualDesc(instance, methodName, args,
                className, desc, returnType, loc);
    }

    /**
     * println/print → System.out.println(Object) / System.out.print(Object)
     */
    /**
     * 部分应用: fun(arg1, _, arg3) → NovaPartialApplication
     * 生成 INVOKE_STATIC "$PartialApplication|mask" 指令，MirInterpreter 拦截处理。
     */
    private int lowerPartialApplicationCall(HirCall expr, MirBuilder builder) {
        int callee = lowerExpr(expr.getCallee(), builder);
        int mask = 0;
        int[] args = new int[expr.getArgs().size()];
        for (int i = 0; i < args.length; i++) {
            Expression arg = expr.getArgs().get(i);
            if (arg instanceof Identifier && "_".equals(((Identifier) arg).getName())) {
                mask |= (1 << i);
                args[i] = builder.emitConstNull(arg.getLocation());
            } else {
                args[i] = lowerExpr(arg, builder);
            }
        }
        int[] allArgs = new int[args.length + 1];
        allArgs[0] = callee;
        System.arraycopy(args, 0, allArgs, 1, args.length);
        return builder.emitInvokeStatic("$PartialApplication|" + mask, allArgs,
                MirType.ofObject("java/lang/Object"), expr.getLocation());
    }

    private int lowerPrintCall(String name, HirCall expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();
        String owner = "com/novalang/runtime/NovaPrint";
        if (expr.getArgs().isEmpty()) {
            // println() 无参
            return builder.emitInvokeStatic(owner + "|println|()V",
                    new int[0], MirType.ofVoid(), loc);
        } else if (expr.getArgs().size() == 1) {
            // println(value) / print(value) 单参
            int[] args = lowerArgs(expr.getArgs(), builder);
            return builder.emitInvokeStatic(owner + "|" + name + "|(Ljava/lang/Object;)V",
                    args, MirType.ofVoid(), loc);
        } else {
            // println(a, b, c) 多参 → varargs
            int sizeConst = builder.emitConstInt(expr.getArgs().size(), loc);
            int arrLocal = builder.emitNewArray(sizeConst, loc);
            for (int i = 0; i < expr.getArgs().size(); i++) {
                int argVal = lowerExpr(expr.getArgs().get(i), builder);
                int idxConst = builder.emitConstInt(i, loc);
                builder.emitIndexSet(arrLocal, idxConst, argVal, loc);
            }
            String varargMethod = "println".equals(name) ? "printlnVarargs" : "printVarargs";
            return builder.emitInvokeStatic(
                    owner + "|" + varargMethod + "|([Ljava/lang/Object;)V",
                    new int[]{arrLocal}, MirType.ofVoid(), loc);
        }
    }

    private int lowerFieldAccess(MemberExpr expr, MirBuilder builder) {
        NestedJavaClassPath nestedPath = resolveNestedJavaClassPath(expr);
        if (nestedPath != null) {
            if (nestedPath.memberName == null) {
                return builder.emitConstClass(
                        nestedPath.owner.getName().replace('.', '/'), expr.getLocation());
            }
            String extra = "$JavaStaticField|"
                    + nestedPath.owner.getName() + "|" + nestedPath.memberName;
            return builder.emitInvokeStatic(extra, new int[0],
                    MirType.ofObject("java/lang/Object"), expr.getLocation());
        }
        // 如果 target 是类名引用（不是局部变量），使用 GETSTATIC
        if (expr.getTarget() instanceof Identifier) {
            String targetName = ((Identifier) expr.getTarget()).getName();
            // javaClass() 常量传播：val Integer = javaClass("java.lang.Integer")
            // → Integer.MAX_VALUE 编译为 GETSTATIC java/lang/Integer.MAX_VALUE
            String jcClass = javaClassBindings.get(targetName);
            if (jcClass != null) {
                String fieldName = expr.getMember();
                // 尝试反射确认静态字段存在
                Class<?> cls = resolveJavaClass(jcClass);
                if (cls != null) {
                    try {
                        java.lang.reflect.Field f = cls.getField(fieldName);
                        if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                            String desc = classToDescriptor(f.getType());
                            MirType retType = descriptorToMirType(desc);
                            return builder.emitGetStatic(jcClass, fieldName, desc, retType,
                                    expr.getLocation());
                        }
                    } catch (NoSuchFieldException ignored) {}
                    // 非静态字段或不存在 → 尝试无参方法
                    java.lang.reflect.Method m = findJavaMethod(cls, fieldName, 0);
                    if (m != null && java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                        String desc = buildJavaMethodDescriptor(m);
                        String retDesc = desc.substring(desc.indexOf(')') + 1);
                        MirType retType = descriptorToMirType(retDesc);
                        String extra = jcClass + "|" + fieldName + "|" + desc;
                        return builder.emitInvokeStatic(extra, new int[0], retType, expr.getLocation());
                    }
                }
            }
            // import java C 后的 C.FIELD：编译路径不能把类名当作普通变量读取。
            // 使用与 import static 相同的运行时桥接，以支持脚本 ClassLoader、内部类和安全策略。
            String importedJavaClass = javaImports.get(targetName);
            if (importedJavaClass != null) {
                Class<?> importedClass = resolveJavaClass(importedJavaClass);
                if (importedClass != null) {
                    java.lang.reflect.Field companion = findJavaCompanionField(importedClass);
                    java.lang.reflect.Method getter = findJavaCompanionGetter(
                            importedClass, expr.getMember());
                    if (companion != null && getter != null) {
                        String ownerInternalName = importedJavaClass.replace('.', '/');
                        String companionInternalName = companion.getType().getName().replace('.', '/');
                        int companionValue = builder.emitGetStatic(ownerInternalName, "Companion",
                                "L" + companionInternalName + ";",
                                MirType.ofObject(companionInternalName), expr.getLocation());
                        String descriptor = buildJavaMethodDescriptor(getter);
                        String returnDescriptor = descriptor.substring(descriptor.indexOf(')') + 1);
                        MirType returnType = descriptorToMirType(returnDescriptor);
                        return builder.emitInvokeVirtualDesc(companionValue, getter.getName(),
                                new int[0], companionInternalName, descriptor, returnType,
                                expr.getLocation());
                    }
                }
                String extra = "$JavaStaticField|" + importedJavaClass + "|" + expr.getMember();
                return builder.emitInvokeStatic(extra, new int[0],
                        MirType.ofObject("java/lang/Object"), expr.getLocation());
            }
            String targetInternalName = resolveKnownNovaClassInternalName(targetName);
            if (targetInternalName != null) {
                // 拦截 ClassName.annotations → 内联构建注解列表
                if ("annotations".equals(expr.getMember())) {
                    return lowerClassAnnotationsAccess(targetInternalName, builder, expr.getLocation());
                }
                // object 单例：通过 INSTANCE 访问实例字段
                if (objectNames.contains(targetInternalName)) {
                    int instance = builder.emitGetStatic(targetInternalName, "INSTANCE",
                            "L" + targetInternalName + ";", MirType.ofObject(targetInternalName),
                            expr.getLocation());
                    return builder.emitGetField(instance, expr.getMember(),
                            MirType.ofObject("java/lang/Object"), expr.getLocation());
                }
                // 枚举条目/静态字段：GETSTATIC
                MirType staticFieldType = enumClassNames.contains(targetInternalName)
                        ? MirType.ofObject(targetInternalName) : MirType.ofObject("java/lang/Object");
                return builder.emitGetStatic(targetInternalName, expr.getMember(),
                        MethodDescriptor.OBJECT_DESC, staticFieldType,
                        expr.getLocation());
            }
        }
        int target = lowerExpr(expr.getTarget(), builder);
        String fieldName = expr.getMember();

        // 对 Java 对象类型：如果字段实际上是无参方法，编译为 INVOKEVIRTUAL
        MirType targetType = target >= 0 && target < builder.getFunction().getLocals().size()
                ? builder.getFunction().getLocals().get(target).getType() : null;

        if (targetType != null && targetType.getClassName() != null) {
            String receiver = targetType.getClassName();
            if (receiver.equals("java/lang/Object")) {
                List<HirField> candidates = new ArrayList<>();
                for (HirField property : scriptExtensionProperties.values()) {
                    if (property.getName().equals(fieldName)) {
                        candidates.add(property);
                    }
                }
                if (!candidates.isEmpty()) {
                    return lowerErasedExtensionProperty(target, fieldName, candidates, builder, expr.getLocation());
                }
            }
            HirField extension = scriptExtensionProperties.get(receiver + ":" + fieldName);
            if (extension != null) {
                MirType resultType = hirTypeToMir(extension.getType());
                String getter = "__extprop__" + receiver.replace("/", "_").replace("$", "_") + "__" + fieldName;
                String descriptor = "(L" + receiver + ";)" + resultType.getDescriptor();
                return builder.emitInvokeStatic(moduleClassName + "|" + getter + "|" + descriptor,
                        new int[] {target}, resultType, expr.getLocation());
            }
        }

        // 数组类型 size/length → GET_FIELD（MirCodeGenerator 会编译为 ARRAYLENGTH）
        if (targetType != null && targetType.getKind() == MirType.Kind.OBJECT
                && targetType.getClassName() != null && targetType.getClassName().startsWith("[")
                && ("size".equals(fieldName) || "length".equals(fieldName))) {
            return builder.emitGetField(target, fieldName,
                    MirType.ofInt(), expr.getLocation());
        }

        if (targetType != null && targetType.getKind() == MirType.Kind.OBJECT
                && targetType.getClassName() != null) {
            String owner = targetType.getClassName();
            Class<?> cls = null;
            if (!classNames.contains(owner)) {
                cls = resolveJavaClass(owner);
            }
            if (cls != null && !"java/lang/Object".equals(owner)) {
                // 擦除为 Object 的接收者必须按实际对象分派，不能静态绑定 Object 的 getter。
                // 1) 同名无参方法（如 size()）
                java.lang.reflect.Method m = findJavaMethod(cls, fieldName, 0);
                // 2) JavaBean getter: value → getValue(), error → getError()
                if (m == null) {
                    String getter = "get" + Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
                    m = findJavaMethod(cls, getter, 0);
                    if (m == null) {
                        // 3) boolean getter: ok → isOk()
                        String isGetter = "is" + Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
                        m = findJavaMethod(cls, isGetter, 0);
                    }
                }
                if (m != null) {
                    String desc = buildJavaMethodDescriptor(m);
                    String retDesc = desc.substring(desc.indexOf(')') + 1);
                    MirType retType = descriptorToMirType(retDesc);
                    if (cls.isInterface()) {
                        return builder.emitInvokeInterfaceDesc(target, m.getName(), new int[0],
                                owner, desc, retType, expr.getLocation());
                    }
                    return builder.emitInvokeVirtualDesc(target, m.getName(), new int[0],
                            owner, desc, retType, expr.getLocation());
                }
            }
        }

        // Nova 类的字段：优先检查自定义 getter
        if (targetType != null && targetType.getKind() == MirType.Kind.OBJECT
                && targetType.getClassName() != null
                && classNames.contains(targetType.getClassName())) {
            String owner = targetType.getClassName();
            if (customGetters.contains(owner + ":" + fieldName)) {
                return builder.emitInvokeVirtualDesc(target, "get$" + fieldName, new int[0],
                        owner, "()Ljava/lang/Object;",
                        MirType.ofObject("java/lang/Object"), expr.getLocation());
            }
            // 字段在声明类型上存在 → 静态 GETFIELD
            // 不存在（如 when is Rect → s.w, s 类型为 Shape）→ 回退到动态解析
            Set<String> ownerFields = classFieldNames.get(owner);
            if (ownerFields != null && ownerFields.contains(fieldName)) {
                return builder.emitGetField(target, fieldName,
                        MirType.ofObject("java/lang/Object"), expr.getLocation());
            }
            // 检查继承链上的父类字段
            String parent = classSuperClass.get(owner);
            while (parent != null) {
                Set<String> parentFields = classFieldNames.get(parent);
                if (parentFields != null && parentFields.contains(fieldName)) {
                    return builder.emitGetField(target, fieldName,
                            MirType.ofObject("java/lang/Object"), expr.getLocation());
                }
                parent = classSuperClass.get(parent);
            }
            // 字段不在声明类型及其父类上 → 回退到下方的动态解析路径
        }
        // 未知类型 → 动态成员解析（invokedynamic bootstrapGetMember）
        InvokeDynamicInfo getInfo = new InvokeDynamicInfo(
                fieldName, "com/novalang/runtime/NovaBootstrap", "bootstrapGetMember",
                "(Ljava/lang/Object;)Ljava/lang/Object;");
        return builder.emitInvokeDynamic(getInfo, new int[]{target},
                MirType.ofObject("java/lang/Object"), expr.getLocation());
    }

    private java.lang.reflect.Method findJavaCompanionMethod(Class<?> owner, String name,
                                                              int[] args, MirBuilder builder) {
        java.lang.reflect.Field companion = findJavaCompanionField(owner);
        if (companion == null) {
            return null;
        }
        return findJavaInstanceMethod(companion.getType(), name, args, builder);
    }

    private int lowerJavaCompanionMethodCall(String javaClass, Class<?> owner,
                                             java.lang.reflect.Method method, int[] args,
                                             MirBuilder builder, SourceLocation loc) {
        java.lang.reflect.Field companion = findJavaCompanionField(owner);
        if (companion == null) {
            return -1;
        }
        String ownerInternalName = javaClass.replace('.', '/');
        String companionInternalName = companion.getType().getName().replace('.', '/');
        int companionValue = builder.emitGetStatic(ownerInternalName, "Companion",
                "L" + companionInternalName + ";",
                MirType.ofObject(companionInternalName), loc);
        String descriptor = buildJavaMethodDescriptor(method);
        String returnDescriptor = descriptor.substring(descriptor.indexOf(')') + 1);
        MirType returnType = descriptorToMirType(returnDescriptor);
        int invocation = builder.emitInvokeVirtualDesc(companionValue, method.getName(), args,
                companionInternalName, descriptor, returnType, loc);
        if (returnType.getKind() == MirType.Kind.VOID) {
            return builder.emitConstNull(loc);
        }
        return invocation;
    }

    private java.lang.reflect.Method findJavaCompanionGetter(Class<?> owner, String propertyName) {
        java.lang.reflect.Field companion = findJavaCompanionField(owner);
        if (companion == null) {
            return null;
        }
        String capitalized = Character.toUpperCase(propertyName.charAt(0)) + propertyName.substring(1);
        String[] getterNames = {"get" + capitalized, "is" + capitalized};
        for (String getterName : getterNames) {
            try {
                java.lang.reflect.Method getter = companion.getType().getMethod(getterName);
                if (java.lang.reflect.Modifier.isStatic(getter.getModifiers())
                        || getter.getParameterCount() != 0) {
                    continue;
                }
                if (getterName.startsWith("is")
                        && getter.getReturnType() != boolean.class
                        && getter.getReturnType() != Boolean.class) {
                    continue;
                }
                return getter;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private java.lang.reflect.Field findJavaCompanionField(Class<?> owner) {
        try {
            java.lang.reflect.Field companion = owner.getField("Companion");
            if (!java.lang.reflect.Modifier.isStatic(companion.getModifiers())) {
                return null;
            }
            return companion;
        } catch (NoSuchFieldException ignored) {
            return null;
        }
    }

    /**
     * 解析已导入 Java 外层类上的嵌套类路径。
     *
     * <p>例如 {@code Outer.Inner.VALUE} 会返回 {@code Inner} 作为静态成员 owner，
     * 而 {@code Outer.Inner} 本身返回嵌套类字面量。解析过程使用当前脚本 ClassLoader，
     * 因此也适用于服务端插件提供的类。</p>
     *
     * @param expression 待解析的成员表达式
     * @return 嵌套类路径；不是已导入 Java 类路径时返回 {@code null}
     */
    private NestedJavaClassPath resolveNestedJavaClassPath(Expression expression) {
        List<String> parts = extractMemberPath(expression);
        if (parts.size() < 2) {
            return null;
        }
        String importedClass = javaImports.get(parts.get(0));
        if (importedClass == null) {
            return null;
        }
        Class<?> owner = resolveJavaClass(importedClass);
        if (owner == null) {
            return null;
        }
        int nestedPartCount = 1;
        for (int index = 1; index < parts.size(); index++) {
            try {
                java.lang.reflect.Field staticField = owner.getField(parts.get(index));
                if (java.lang.reflect.Modifier.isStatic(staticField.getModifiers())) {
                    break;
                }
            } catch (NoSuchFieldException ignored) {
                // 没有同名静态字段时继续尝试解析嵌套类型。
            }
            if (hasPublicStaticMethod(owner, parts.get(index))) {
                break;
            }
            Class<?> nestedClass = resolveJavaClass(owner.getName() + "." + parts.get(index));
            if (nestedClass == null) {
                break;
            }
            owner = nestedClass;
            nestedPartCount++;
        }
        int remainingMemberCount = parts.size() - nestedPartCount;
        if (nestedPartCount == 1 || remainingMemberCount > 1) {
            return null;
        }
        String memberName = remainingMemberCount == 1
                ? parts.get(nestedPartCount) : null;
        return new NestedJavaClassPath(owner, memberName);
    }

    private boolean hasPublicStaticMethod(Class<?> owner, String name) {
        java.lang.reflect.Method[] methods = owner.getMethods();
        for (java.lang.reflect.Method method : methods) {
            if (method.getName().equals(name)
                    && java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 将成员表达式展开为根标识符到末端成员的名称列表。
     *
     * @param expression 成员表达式
     * @return 成员路径；无法从标识符开始时返回空列表
     */
    private List<String> extractMemberPath(Expression expression) {
        LinkedList<String> parts = new LinkedList<>();
        Expression current = expression;
        while (current instanceof MemberExpr) {
            MemberExpr member = (MemberExpr) current;
            parts.addFirst(member.getMember());
            current = member.getTarget();
        }
        if (!(current instanceof Identifier)) {
            return Collections.emptyList();
        }
        parts.addFirst(((Identifier) current).getName());
        return parts;
    }

    /** 已导入 Java 嵌套类及其待访问静态成员。 */
    private static final class NestedJavaClassPath {
        private final Class<?> owner;
        private final String memberName;

        private NestedJavaClassPath(Class<?> owner, String memberName) {
            this.owner = owner;
            this.memberName = memberName;
        }
    }

    /**
     * 内联生成 ClassName.annotations 的注解列表。
     * 返回一个 ArrayList，每个元素为 LinkedHashMap{name: String, args: LinkedHashMap}。
     */
    private int lowerClassAnnotationsAccess(String className, MirBuilder builder, SourceLocation loc) {
        List<HirAnnotation> annotations = classAnnotationData.getOrDefault(className, Collections.emptyList());

        // new ArrayList()
        int list = builder.emitNewObject("java/util/ArrayList", new int[0], loc);

        for (HirAnnotation ann : annotations) {
            // new LinkedHashMap()
            int map = builder.emitNewObject("java/util/LinkedHashMap", new int[0], loc);

            // map.put("name", annotationName)
            int nameKey = builder.emitConstString("name", loc);
            int nameVal = builder.emitConstString(ann.getName(), loc);
            builder.emitInvokeVirtualDesc(map, "put", new int[]{nameKey, nameVal},
                    "java/util/LinkedHashMap",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    MirType.ofObject("java/lang/Object"), loc);

            // new LinkedHashMap() for args
            int argsMap = builder.emitNewObject("java/util/LinkedHashMap", new int[0], loc);
            for (Map.Entry<String, Expression> entry : ann.getArgs().entrySet()) {
                int argKey = builder.emitConstString(entry.getKey(), loc);
                int argVal = lowerExpr(entry.getValue(), builder);
                builder.emitInvokeVirtualDesc(argsMap, "put", new int[]{argKey, argVal},
                        "java/util/LinkedHashMap",
                        "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                        MirType.ofObject("java/lang/Object"), loc);
            }

            // map.put("args", argsMap)
            int argsKey = builder.emitConstString("args", loc);
            builder.emitInvokeVirtualDesc(map, "put", new int[]{argsKey, argsMap},
                    "java/util/LinkedHashMap",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    MirType.ofObject("java/lang/Object"), loc);

            // list.add(map)
            builder.emitInvokeVirtualDesc(list, "add", new int[]{map},
                    "java/util/ArrayList", "(Ljava/lang/Object;)Z",
                    MirType.ofInt(), loc);
        }

        return list;
    }

    private int lowerIndex(IndexExpr expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();
        int target = lowerExpr(expr.getTarget(), builder);

        // Range 切片：target[start..end] → INDEX_GET + NovaRange
        if (expr.getIndex() instanceof RangeExpr) {
            int rangeIndex = lowerExpr(expr.getIndex(), builder);
            return builder.emitIndexGet(target, rangeIndex,
                    MirType.ofObject("java/lang/Object"), loc);
        }

        int index = lowerExpr(expr.getIndex(), builder);

        // 运算符重载: Nova 类的 get() 方法
        MirType targetType = target >= 0 && target < builder.getFunction().getLocals().size()
                ? builder.getFunction().getLocals().get(target).getType() : null;
        if (targetType != null && targetType.getKind() == MirType.Kind.OBJECT
                && targetType.getClassName() != null
                && classNames.contains(targetType.getClassName())
                && hasNovaMethod(targetType.getClassName(), "get")) {
            String owner = targetType.getClassName();
            String desc = lookupNovaMethodDesc(owner, "get", 1);
            MirType retType = inferNovaMethodReturnType(owner, "get", desc);
            return builder.emitInvokeVirtualDesc(target, "get", new int[]{index},
                    owner, desc, retType, loc);
        }

        // int[] 数组元素类型为 INT
        MirType resultType = MirType.ofObject("java/lang/Object");
        List<MirLocal> locals = builder.getFunction().getLocals();
        if (target >= 0 && target < locals.size()) {
            MirType tt = locals.get(target).getType();
            if ("[I".equals(tt.getClassName())) {
                resultType = MirType.ofInt();
            }
        }
        return builder.emitIndexGet(target, index, resultType, loc);
    }

    private int lowerAssign(AssignExpr expr, MirBuilder builder) {
        int value = lowerExpr(expr.getValue(), builder);
        // 如果目标是已知局部变量，按当前词法作用域查找并赋值
        if (expr.getTarget() instanceof Identifier) {
            String varName = ((Identifier) expr.getTarget()).getName();
            FunctionScopeState currentScope = scopeState(builder);
            int visibleLocal = resolveVisibleLocal(varName, builder);
            if (visibleLocal >= 0) {
                Integer boxLocal = currentScope.boxedLocalByOrigIndex.get(visibleLocal);
                if (boxLocal != null) {
                    int zeroConst = builder.emitConstInt(0, expr.getLocation());
                    builder.emitIndexSet(boxLocal, zeroConst, value, expr.getLocation());
                    // 顶层 var + boxing: 同步到 $Module 静态字段 + ScriptContext
                    if (currentScope.topLevelVarLocalIndices.contains(visibleLocal)) {
                        builder.emitPutStatic(moduleClassName, varName,
                                "Ljava/lang/Object;", value, expr.getLocation());
                        emitScriptContextSet(builder, varName, value, expr.getLocation());
                    }
                    return value;
                }
                builder.emitMoveTo(value, visibleLocal, expr.getLocation());
                // 顶层 var → 同步写入 $Module 静态字段 + ScriptContext（REPL 兼容）
                if (currentScope.topLevelVarLocalIndices.contains(visibleLocal)) {
                    builder.emitPutStatic(moduleClassName, varName,
                            "Ljava/lang/Object;", value, expr.getLocation());
                    emitScriptContextSet(builder, varName, value, expr.getLocation());
                }
                return visibleLocal;
            }
            List<MirLocal> locals = builder.getFunction().getLocals();
            // lambda 内部对已装箱可变捕获赋值：通过 this.field 访问 Object[] box
            if (currentScope.boxedCaptureFields.contains(varName)) {
                for (MirLocal local : locals) {
                    if ("this".equals(local.getName())) {
                        int fieldVal = builder.emitGetField(local.getIndex(), varName,
                                MirType.ofObject("java/lang/Object"), expr.getLocation());
                        int zeroConst = builder.emitConstInt(0, expr.getLocation());
                        builder.emitIndexSet(fieldVal, zeroConst, value, expr.getLocation());
                        // 顶层 var + boxing: 同步到 $Module 静态字段 + ScriptContext
                        if (topLevelFieldNames.containsKey(varName)
                                && !Boolean.TRUE.equals(topLevelFieldNames.get(varName))) {
                            builder.emitPutStatic(moduleClassName, varName,
                                    "Ljava/lang/Object;", value, expr.getLocation());
                            emitScriptContextSet(builder, varName, value, expr.getLocation());
                        }
                        return value;
                    }
                }
            }
            // 顶层 var → PUTSTATIC（从 lambda/顶层函数内赋值，无同名局部变量）
            if (topLevelFieldNames.containsKey(varName)
                    && !Boolean.TRUE.equals(topLevelFieldNames.get(varName))) {
                builder.emitPutStatic(moduleClassName, varName,
                        "Ljava/lang/Object;", value, expr.getLocation());
                emitScriptContextSet(builder, varName, value, expr.getLocation());
                return value;
            }
            // 隐式 this 字段赋值
            for (MirLocal local : locals) {
                if ("this".equals(local.getName())) {
                    MirType thisType = local.getType();
                    if (thisType.getKind() == MirType.Kind.OBJECT && thisType.getClassName() != null) {
                        // 检查是否真的是类字段，避免将外部变量赋值误当成 this.field
                        // 跳过: Lambda 类（捕获字段不在 classFieldNames）、$Module 容器类
                        if (!thisType.getClassName().contains("$Lambda$")
                                && !thisType.getClassName().equals(moduleClassName)
                                && classFieldNames.containsKey(thisType.getClassName())) {
                            Set<String> fields = classFieldNames.get(thisType.getClassName());
                            if (fields == null || !fields.contains(varName)) {
                                break; // 不是类字段 → 走 NovaScriptContext.set 路径
                            }
                        }
                        // 自定义 setter → 调用 set$fieldName(value)
                        if (customSetters.contains(thisType.getClassName() + ":" + varName)) {
                            builder.emitInvokeVirtualDesc(local.getIndex(), "set$" + varName,
                                    new int[]{value}, thisType.getClassName(),
                                    "(Ljava/lang/Object;)V", MirType.ofVoid(), expr.getLocation());
                            return value;
                        }
                        // 普通字段 → SET_FIELD
                        builder.emitSetField(local.getIndex(), varName, value, expr.getLocation());
                        return value;
                    }
                    break;
                }
            }
            // 顶层 var → PUTSTATIC + ScriptContext（从顶层函数内赋值的情况）
            if (topLevelFieldNames.containsKey(varName)
                    && !Boolean.TRUE.equals(topLevelFieldNames.get(varName))) {
                builder.emitPutStatic(moduleClassName, varName,
                        "Ljava/lang/Object;", value, expr.getLocation());
                emitScriptContextSet(builder, varName, value, expr.getLocation());
                return value;
            }
            // 脚本模式: 外部变量赋值 → NovaScriptContext.set(name, value)
            if (scriptMode) {
                int nameConst = builder.emitConstString(varName, expr.getLocation());
                builder.emitInvokeStatic(
                        scriptContextOwner() + "|set|(Ljava/lang/String;Ljava/lang/Object;)V",
                        new int[]{nameConst, value},
                        MirType.ofVoid(), expr.getLocation());
                return value;
            }
        }
        // 字段赋值: obj.field = value
        if (expr.getTarget() instanceof MemberExpr) {
            MemberExpr fa = (MemberExpr) expr.getTarget();
            int target = lowerExpr(fa.getTarget(), builder);
            String fieldName = fa.getMember();
            MirType targetType = target >= 0 && target < builder.getFunction().getLocals().size()
                    ? builder.getFunction().getLocals().get(target).getType() : null;
            if (targetType != null && targetType.getKind() == MirType.Kind.OBJECT
                    && targetType.getClassName() != null) {
                String owner = targetType.getClassName();
                // 自定义 setter → 调用 set$fieldName(value)
                if (customSetters.contains(owner + ":" + fieldName)) {
                    builder.emitInvokeVirtualDesc(target, "set$" + fieldName, new int[]{value},
                            owner, "(Ljava/lang/Object;)V",
                            MirType.ofVoid(), expr.getLocation());
                    return value;
                }
                // 普通字段 → SET_FIELD
                if (classNames.contains(owner)) {
                    builder.emitSetField(target, fieldName, value, expr.getLocation());
                    return value;
                }
            }
            // 未知类型 → 动态成员赋值（invokedynamic bootstrapSetMember）
            InvokeDynamicInfo setInfo = new InvokeDynamicInfo(
                    fieldName, "com/novalang/runtime/NovaBootstrap", "bootstrapSetMember",
                    "(Ljava/lang/Object;Ljava/lang/Object;)V");
            builder.emitInvokeDynamic(setInfo, new int[]{target, value},
                    MirType.ofVoid(), expr.getLocation());
            return value;
        }
        // 索引赋值: target[index] = value
        if (expr.getTarget() instanceof IndexExpr) {
            IndexExpr idx = (IndexExpr) expr.getTarget();
            int target = lowerExpr(idx.getTarget(), builder);
            int index = lowerExpr(idx.getIndex(), builder);
            // 运算符重载: Nova 类的 set() 方法
            MirType targetType = target >= 0 && target < builder.getFunction().getLocals().size()
                    ? builder.getFunction().getLocals().get(target).getType() : null;
            if (targetType != null && targetType.getKind() == MirType.Kind.OBJECT
                    && targetType.getClassName() != null
                    && classNames.contains(targetType.getClassName())
                    && hasNovaMethod(targetType.getClassName(), "set")) {
                String owner = targetType.getClassName();
                String desc = lookupNovaMethodDesc(owner, "set", 2);
                builder.emitInvokeVirtualDesc(target, "set", new int[]{index, value},
                        owner, desc, MirType.ofVoid(), expr.getLocation());
                return value;
            }
            builder.emitIndexSet(target, index, value, expr.getLocation());
            return value;
        }
        return builder.emitMove(value, MirType.ofObject("java/lang/Object"), expr.getLocation());
    }

    private int lowerTypeCheck(TypeCheckExpr expr, MirBuilder builder) {
        int operand = lowerExpr(expr.getOperand(), builder);
        String typeName = typeNameForRuntimeCheck(expr.getHirTargetType());
        int result = builder.emitTypeCheck(operand, typeName, expr.getLocation());
        if (expr.isNegated()) {
            result = builder.emitUnary(UnaryOp.NOT, result, MirType.ofBoolean(), expr.getLocation());
        }
        return result;
    }

    private int lowerTypeCast(TypeCastExpr expr, MirBuilder builder) {
        int operand = lowerExpr(expr.getOperand(), builder);
        String typeName = typeNameForRuntimeCheck(expr.getHirTargetType());
        // 安全转换 as? → 前缀 "?|" 标记，运行时非匹配返回 null
        if (expr.isSafe()) {
            typeName = "?|" + typeName;
        }
        // 可空目标类型 as T? → 后缀 "|?" 标记，运行时允许 null 通过
        HirType targetType = expr.getHirTargetType();
        if (targetType != null && targetType.isNullable() && !expr.isSafe()) {
            typeName = typeName + "|?";
        }
        return builder.emitTypeCast(operand, typeName,
                hirTypeToMir(expr.getHirTargetType()), expr.getLocation());
    }

    /** 类型检查/转换用的类型名：保留 reified 类型参数原名，其余走 typeToInternalName */
    private String typeNameForRuntimeCheck(HirType type) {
        if (type instanceof ClassType) {
            String name = ((ClassType) type).getName();
            if (currentFunctionTypeParams.contains(name)) {
                return name; // 保留类型参数名，运行时通过 reifiedTypes 解析
            }
        }
        return typeToInternalName(type);
    }

    private int lowerNew(HirNew expr, MirBuilder builder) {
        int[] args = lowerArgs(expr.getArgs(), builder);
        return builder.emitNewObject(expr.getClassName(), args, expr.getLocation());
    }

    private int lowerCollectionLiteral(HirCollectionLiteral expr, MirBuilder builder) {
        SourceLocation loc = expr.getLocation();

        if (expr.getKind() == HirCollectionLiteral.Kind.MAP) {
            // HashMap + put(key, value) for each entry
            int map = builder.emitNewObject("java/util/HashMap", new int[0], loc);
            for (Expression element : expr.getElements()) {
                if (element instanceof BinaryExpr && ((BinaryExpr) element).getOperator() == BinaryExpr.BinaryOp.TO) {
                    BinaryExpr pair = (BinaryExpr) element;
                    int key = lowerExpr(pair.getLeft(), builder);
                    int value = lowerExpr(pair.getRight(), builder);
                    builder.emitInvokeVirtualDesc(map, "put", new int[]{key, value},
                            "java/util/HashMap",
                            "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                            MirType.ofObject("java/lang/Object"), loc);
                }
            }
            return map;
        }

        boolean isSet = expr.getKind() == HirCollectionLiteral.Kind.SET;
        String collClass = isSet ? "java/util/LinkedHashSet" : "java/util/ArrayList";
        int coll = builder.emitNewObject(collClass, new int[0], loc);
        List<Expression> elements = expr.getElements();
        for (int i = 0; i < elements.size(); i++) {
            int elem = lowerExpr(elements.get(i), builder);
            if (expr.isSpread(i)) {
                builder.emitInvokeVirtualDesc(coll, "addAll", new int[]{elem},
                        collClass, "(Ljava/util/Collection;)Z",
                        MirType.ofBoolean(), loc);
            } else {
                builder.emitInvokeVirtualDesc(coll, "add", new int[]{elem},
                        collClass, "(Ljava/lang/Object;)Z",
                        MirType.ofBoolean(), loc);
            }
        }
        return coll;
    }

    // ========== 类型转换辅助 ==========

    /** HirType → 显示名（用于 reified 类型参数编码） */
    private static String hirTypeDisplayName(HirType type) {
        if (type instanceof ClassType) return ((ClassType) type).getName();
        if (type instanceof PrimitiveType) {
            switch (((PrimitiveType) type).getKind()) {
                case INT: return "Int"; case LONG: return "Long";
                case FLOAT: return "Float"; case DOUBLE: return "Double";
                case BOOLEAN: return "Boolean"; case CHAR: return "Char";
                default: return ((PrimitiveType) type).getKind().name();
            }
        }
        return type.toString();
    }

    private static String primitiveKindToArrayDesc(PrimitiveType.Kind kind) {
        switch (kind) {
            case INT:     return "[I";
            case LONG:    return "[J";
            case DOUBLE:  return "[D";
            case FLOAT:   return "[F";
            case BOOLEAN: return "[Z";
            case CHAR:    return "[C";
            default:      return null;
        }
    }

    private MirType hirTypeToMir(HirType type) {
        if (type == null) return MirType.ofDynamic(false);
        if (type instanceof PrimitiveType) {
            // 可空原始类型（Int?, Long? 等）→ Object，因为 JVM 原始类型不能为 null
            if (type.isNullable()) {
                return MirType.ofObject(typeToInternalName(type), true);
            }
            switch (((PrimitiveType) type).getKind()) {
                case INT: return MirType.ofInt();
                case LONG: return MirType.ofLong();
                case FLOAT: return MirType.ofFloat();
                case DOUBLE: return MirType.ofDouble();
                case BOOLEAN: return MirType.ofBoolean();
                case CHAR: return MirType.ofChar();
                case UNIT: return MirType.ofVoid();
                case NOTHING: return MirType.ofVoid();
            }
        }
        if (type instanceof ClassType) {
            ClassType classType = (ClassType) type;
            String name = classType.getName().replace('.', '/');
            if ("dynamic".equals(name) || "Dynamic".equals(name)) {
                return MirType.ofDynamic(type.isNullable());
            }
            // typealias 展开
            HirType aliasTarget = name.contains("/") ? null : typeAliasMap.get(name);
            if (aliasTarget != null) {
                return hirTypeToMir(type.isNullable() ? aliasTarget.withNullable(true) : aliasTarget);
            }
            List<MirType> mirTypeArgs = Collections.emptyList();
            List<HirType> hirTypeArgs = classType.getTypeArgs();
            if (hirTypeArgs != null && !hirTypeArgs.isEmpty()) {
                mirTypeArgs = new ArrayList<MirType>(hirTypeArgs.size());
                for (HirType arg : hirTypeArgs) {
                    if (arg == null) {
                        mirTypeArgs.add(MirType.ofWildcard());
                    } else {
                        mirTypeArgs.add(hirTypeToMir(arg));
                    }
                }
            }
            // nova.Xxx 限定名 → 内置类型
            if (name.startsWith("nova/") && !name.substring(5).contains("/")) {
                String simpleName = name.substring(5);
                String boxed = NovaTypeNames.toBoxedInternalName(simpleName);
                if (boxed != null) return MirType.ofObject(boxed, type.isNullable(), mirTypeArgs);
            }
            if (!name.contains("/")) {
                String localName = localClassInternalName(name);
                if (classNames.contains(localName) || interfaceNames.contains(localName)) {
                    name = localName;
                } else if (externalTypeNames.contains(name) || externalTypeNames.contains(localName)) {
                    // 外部 Nova 类型在当前模块中尚未输出字节码，不能当成 Java 类探测。
                } else {
                    String boxed = NovaTypeNames.toBoxedInternalName(name);
                    if (boxed != null) return MirType.ofObject(boxed, type.isNullable(), mirTypeArgs);
                    Class<?> javaClass = resolveJavaClass(name);
                    if (javaClass != null) name = javaClass.getName().replace('.', '/');
                }
            } else {
                Class<?> javaClass = resolveJavaClass(name);
                if (javaClass != null) {
                    name = javaClass.getName().replace('.', '/');
                }
            }
            return MirType.ofObject(name, type.isNullable(), mirTypeArgs);
        }
        return MirType.ofDynamic(type.isNullable());
    }

    private String typeToInternalName(HirType type) {
        if (type instanceof ClassType) {
            // dynamic 鍦?IR/MIR 涓粺涓€鏄犲皠涓?Object锛岃繍琛屾椂鍐嶈蛋鍔ㄦ€佸垎娲?
            if ("dynamic".equals(((ClassType) type).getName()) || "Dynamic".equals(((ClassType) type).getName())) {
                return "java/lang/Object";
            }
            String name = ((ClassType) type).getName().replace('.', '/');
            // nova.Xxx 限定名 → 内置类型（遮蔽时可用 nova.Result 等访问内置类型）
            if (name.startsWith("nova/") && !name.substring(5).contains("/")) {
                String simpleName = name.substring(5);
                String boxed = NovaTypeNames.toBoxedInternalName(simpleName);
                if (boxed != null) return boxed;
                if ("Ok".equals(simpleName) || "Err".equals(simpleName)
                        || "Result".equals(simpleName)) return simpleName;
            }
            // 限定 Java 类型仍需解析嵌套类的二进制名称。
            if (name.contains("/")) {
                Class<?> javaClass = resolveJavaClass(name);
                if (javaClass != null) {
                    return javaClass.getName().replace('.', '/');
                }
                return name;
            }
            // typealias 展开：递归解析别名到目标类型
            HirType aliasTarget = typeAliasMap.get(name);
            if (aliasTarget != null) return typeToInternalName(aliasTarget);
            // 用户定义的类/接口优先于内置类型映射（允许遮蔽 Result 等内置名）
            String localName = localClassInternalName(name);
            if (classNames.contains(localName) || interfaceNames.contains(localName)) {
                return localName;
            }
            if (externalTypeNames.contains(name)) return name;
            // Nova 原始类型名 → JVM 装箱类型（用于 INSTANCEOF 等指令）
            String boxed = NovaTypeNames.toBoxedInternalName(name);
            if (boxed != null) return boxed;
            // Nova 内置特殊类型：直接返回（供 MirInterpreter.isInstanceOf 识别）
            if ("Ok".equals(name) || "Err".equals(name) || "Result".equals(name)) return name;
            // 尝试 Java 类型解析
            Class<?> javaClass = resolveJavaClass(name);
            if (javaClass != null) return javaClass.getName().replace('.', '/');
            // 防御性回退：未解析的类型参数（1-2 个大写字母）→ Object
            if (name.length() <= 2 && Character.isUpperCase(name.charAt(0))) {
                return "java/lang/Object";
            }
            return name;
        }
        if (type instanceof PrimitiveType) {
            switch (((PrimitiveType) type).getKind()) {
                case INT:     return "java/lang/Integer";
                case LONG:    return "java/lang/Long";
                case FLOAT:   return "java/lang/Float";
                case DOUBLE:  return "java/lang/Double";
                case BOOLEAN: return "java/lang/Boolean";
                case CHAR:    return "java/lang/Character";
                default:      return "java/lang/Object";
            }
        }
        return "java/lang/Object";
    }


    /**
     * 通过反射查找 Java 类的方法（按名称和参数数量匹配）。
     * Nova 值全部为装箱 Object，因此优先选择参数为引用类型的重载，
     * 避免选中 append(boolean) 导致运行时 ClassCastException。
     */
    private java.lang.reflect.Method findJavaMethod(Class<?> clazz, String name, int argCount) {
        String cacheKey = clazz.getName() + "#" + name + "#" + argCount;
        java.lang.reflect.Method cached = javaMethodCache.get(cacheKey);
        if (cached != null) return cached;
        // 哨兵值检查：null 表示未缓存，用 containsKey 区分"未查找"和"查找无结果"
        if (javaMethodCache.containsKey(cacheKey)) return null;

        java.lang.reflect.Method best = null;
        int bestPrimitiveCount = Integer.MAX_VALUE;
        for (java.lang.reflect.Method m : clazz.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == argCount) {
                int primitiveCount = 0;
                for (Class<?> pt : m.getParameterTypes()) {
                    if (pt.isPrimitive()) primitiveCount++;
                }
                if (best == null || primitiveCount < bestPrimitiveCount
                        || (primitiveCount == bestPrimitiveCount
                            && m.getDeclaringClass().isAssignableFrom(best.getDeclaringClass()))) {
                    best = m;
                    bestPrimitiveCount = primitiveCount;
                }
            }
        }
        javaMethodCache.put(cacheKey, best);
        return best;
    }

    /**
     * 作用域函数只接受尾随 Lambda 语法。普通的 `receiver.apply(value)` 必须保留为
     * 接收者方法调用，不能因为名称与标准库作用域函数相同而把 value 当成 Lambda。
     */
    private boolean isScopeFunctionSyntax(String methodName, List<Expression> sourceArgs) {
        if (!MethodSemantics.isScopeFunction(methodName, sourceArgs.size())) {
            return false;
        }
        return sourceArgs.size() == 1 && sourceArgs.get(0) instanceof HirLambda;
    }

    /** 显式传入兼容数组时保留 JVM 固定参数调用，不能由 collector 再包装一层。 */
    private boolean hasExplicitVarargsArray(java.lang.reflect.Method method, int[] args, MirBuilder builder) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        if (args.length != parameterTypes.length) {
            return false;
        }
        Class<?>[] argumentTypes = inferJavaArgTypes(args, builder);
        Class<?> lastArgumentType = argumentTypes[argumentTypes.length - 1];
        return lastArgumentType != null && lastArgumentType.isArray()
                && parameterTypes[parameterTypes.length - 1].isAssignableFrom(lastArgumentType);
    }

    /** Workspace 的静态链接可能擦除返回类型，扩展属性按真实接收者类型分派。 */
    private int lowerErasedExtensionProperty(int target, String name, List<HirField> candidates,
                                             MirBuilder builder, SourceLocation location) {
        MirType objectType = MirType.ofObject("java/lang/Object");
        int result = builder.newLocal("$extensionProperty", objectType);
        BasicBlock end = builder.newBlock();
        for (HirField candidate : candidates) {
            String receiver = typeToInternalName(candidate.getReceiverType());
            int matches = builder.emitTypeCheck(target, receiver, location);
            BasicBlock selected = builder.newBlock();
            BasicBlock next = builder.newBlock();
            builder.emitBranch(matches, selected.getId(), next.getId(), location);
            builder.switchToBlock(selected);
            MirType returnType = hirTypeToMir(candidate.getType());
            String getter = "__extprop__" + receiver.replace("/", "_").replace("$", "_") + "__" + name;
            int value = builder.emitInvokeStatic(moduleClassName + "|" + getter + "|(L" + receiver + ";)" + returnType.getDescriptor(),
                    new int[] {target}, returnType, location);
            builder.emitMoveTo(value, result, location);
            builder.emitGoto(end.getId(), location);
            builder.switchToBlock(next);
        }
        int member = builder.emitGetField(target, name, objectType, location);
        builder.emitMoveTo(member, result, location);
        builder.emitGoto(end.getId(), location);
        builder.switchToBlock(end);
        return result;
    }

    /**
     * 按 MIR 实参类型解析 Java 实例方法。参数仍为 Object 时，如果同名同参数数量存在
     * 多个候选，就必须留给运行时用真实值选择，不能按反射枚举顺序硬编码描述符。
     */
    private java.lang.reflect.Method findJavaInstanceMethod(Class<?> clazz, String name,
                                                             int[] args, MirBuilder builder) {
        Class<?>[] argTypes = inferJavaArgTypes(args, builder);
        List<java.lang.reflect.Method> candidates = new ArrayList<java.lang.reflect.Method>();
        int sameArityCount = 0;
        for (java.lang.reflect.Method method : clazz.getMethods()) {
            if (!method.getName().equals(name)
                    || java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            candidates.add(method);
            if (!method.isVarArgs() && method.getParameterCount() == argTypes.length) {
                sameArityCount++;
            }
        }
        boolean hasUnknownArgument = false;
        for (Class<?> argType : argTypes) {
            if (argType == Object.class) {
                hasUnknownArgument = true;
                break;
            }
        }
        if (hasUnknownArgument && sameArityCount > 1) {
            return null;
        }
        return JavaOverloadResolver.selectBestMethod(candidates, false, argTypes);
    }

    /**
     * 构建 Java 方法的 JVM 描述符。参数全部用 Object 包装（兼容全装箱策略），
     * 返回类型使用真实类型（调用端由 boxReturnIfPrimitive 处理）。
     */
    private String buildJavaMethodDesc(java.lang.reflect.Method method) {
        StringBuilder desc = new StringBuilder("(");
        for (Class<?> pt : method.getParameterTypes()) {
            desc.append(javaTypeDescriptor(pt));
        }
        desc.append(")");
        desc.append(javaTypeDescriptor(method.getReturnType()));
        return desc.toString();
    }

    private String javaTypeDescriptor(Class<?> type) {
        if (type == void.class) return "V";
        if (type == boolean.class) return "Z";
        if (type == byte.class) return "B";
        if (type == char.class) return "C";
        if (type == short.class) return "S";
        if (type == int.class) return "I";
        if (type == long.class) return "J";
        if (type == float.class) return "F";
        if (type == double.class) return "D";
        if (type.isArray()) return "[" + javaTypeDescriptor(type.getComponentType());
        return "L" + type.getName().replace('.', '/') + ";";
    }

    private MirType javaReturnTypeToMir(Class<?> returnType) {
        if (returnType == void.class) return MirType.ofVoid();
        if (returnType == int.class) return MirType.ofInt();
        if (returnType == long.class) return MirType.ofLong();
        if (returnType == float.class) return MirType.ofFloat();
        if (returnType == double.class) return MirType.ofDouble();
        if (returnType == boolean.class) return MirType.ofBoolean();
        return MirType.ofObject(returnType.getName().replace('.', '/'));
    }

    /**
     * 递归收集 HIR 节点中所有 Identifier 的名称。
     */
    private void collectVarRefs(AstNode node, Set<String> refs) {
        if (node == null) return;
        if (node instanceof Identifier) {
            refs.add(((Identifier) node).getName());
        } else if (node instanceof BinaryExpr) {
            collectVarRefs(((BinaryExpr) node).getLeft(), refs);
            collectVarRefs(((BinaryExpr) node).getRight(), refs);
        } else if (node instanceof UnaryExpr) {
            collectVarRefs(((UnaryExpr) node).getOperand(), refs);
        } else if (node instanceof HirCall) {
            collectVarRefs(((HirCall) node).getCallee(), refs);
            for (Expression arg : ((HirCall) node).getArgs()) collectVarRefs(arg, refs);
        } else if (node instanceof MemberExpr) {
            collectVarRefs(((MemberExpr) node).getTarget(), refs);
        } else if (node instanceof IndexExpr) {
            collectVarRefs(((IndexExpr) node).getTarget(), refs);
            collectVarRefs(((IndexExpr) node).getIndex(), refs);
        } else if (node instanceof AssignExpr) {
            collectVarRefs(((AssignExpr) node).getTarget(), refs);
            collectVarRefs(((AssignExpr) node).getValue(), refs);
        } else if (node instanceof Block) {
            for (Statement stmt : ((Block) node).getStatements()) collectVarRefs(stmt, refs);
        } else if (node instanceof ExpressionStmt) {
            collectVarRefs(((ExpressionStmt) node).getExpression(), refs);
        } else if (node instanceof HirDeclStmt) {
            HirDecl decl = ((HirDeclStmt) node).getDeclaration();
            if (decl instanceof HirField && ((HirField) decl).hasInitializer()) {
                collectVarRefs(((HirField) decl).getInitializer(), refs);
            }
            // 嵌套函数声明：收集默认值（属于外层作用域）+ 深度模式递归 body
            if (decl instanceof HirFunction) {
                HirFunction func = (HirFunction) decl;
                for (HirParam param : func.getParams()) {
                    if (param.getDefaultValue() != null) {
                        collectVarRefs(param.getDefaultValue(), refs);
                    }
                }
                if (deepVarRefCollection) {
                    collectVarRefs(func.getBody(), refs);
                }
            }
        } else if (node instanceof ReturnStmt) {
            collectVarRefs(((ReturnStmt) node).getValue(), refs);
        } else if (node instanceof IfStmt) {
            collectVarRefs(((IfStmt) node).getCondition(), refs);
            collectVarRefs(((IfStmt) node).getThenBranch(), refs);
            collectVarRefs(((IfStmt) node).getElseBranch(), refs);
        } else if (node instanceof ConditionalExpr) {
            collectVarRefs(((ConditionalExpr) node).getCondition(), refs);
            collectVarRefs(((ConditionalExpr) node).getThenExpr(), refs);
            collectVarRefs(((ConditionalExpr) node).getElseExpr(), refs);
        } else if (node instanceof BlockExpr) {
            for (Statement stmt : ((BlockExpr) node).getStatements()) collectVarRefs(stmt, refs);
            collectVarRefs(((BlockExpr) node).getResult(), refs);
        } else if (node instanceof TypeCheckExpr) {
            collectVarRefs(((TypeCheckExpr) node).getOperand(), refs);
        } else if (node instanceof TypeCastExpr) {
            collectVarRefs(((TypeCastExpr) node).getOperand(), refs);
        } else if (node instanceof NotNullExpr) {
            collectVarRefs(((NotNullExpr) node).getOperand(), refs);
        } else if (node instanceof HirCollectionLiteral) {
            for (Expression elem : ((HirCollectionLiteral) node).getElements()) collectVarRefs(elem, refs);
        } else if (node instanceof HirLambda) {
            // 处理参数默认值（属于外层作用域）
            HirLambda lambda = (HirLambda) node;
            for (HirParam param : lambda.getParams()) {
                if (param.getDefaultValue() != null) {
                    collectVarRefs(param.getDefaultValue(), refs);
                }
            }
            // 深度模式：递归进入嵌套 lambda body（用于外层 lambda 的传递性捕获分析）
            if (deepVarRefCollection) {
                collectVarRefs(lambda.getBody(), refs);
            }
        } else if (node instanceof ForStmt) {
            ForStmt forStmt = (ForStmt) node;
            collectVarRefs(forStmt.getIterable(), refs);
            collectVarRefs(forStmt.getBody(), refs);
        } else if (node instanceof CStyleForStmt) {
            CStyleForStmt cfor = (CStyleForStmt) node;
            collectVarRefs(cfor.getInit(), refs);
            collectVarRefs(cfor.getCondition(), refs);
            collectVarRefs(cfor.getUpdate(), refs);
            collectVarRefs(cfor.getBody(), refs);
        } else if (node instanceof WhileStmt) {
            WhileStmt ws = (WhileStmt) node;
            collectVarRefs(ws.getCondition(), refs);
            collectVarRefs(ws.getBody(), refs);
        } else if (node instanceof DoWhileStmt) {
            DoWhileStmt dws = (DoWhileStmt) node;
            collectVarRefs(dws.getBody(), refs);
            collectVarRefs(dws.getCondition(), refs);
        } else if (node instanceof HirTry) {
            HirTry tryStmt = (HirTry) node;
            collectVarRefs(tryStmt.getTryBlock(), refs);
            for (HirTry.CatchClause catchClause : tryStmt.getCatches()) {
                collectVarRefs(catchClause.getBody(), refs);
            }
            collectVarRefs(tryStmt.getFinallyBlock(), refs);
        } else if (node instanceof ThrowStmt) {
            collectVarRefs(((ThrowStmt) node).getException(), refs);
        } else if (node instanceof ElvisExpr) {
            collectVarRefs(((ElvisExpr) node).getLeft(), refs);
            collectVarRefs(((ElvisExpr) node).getRight(), refs);
        } else if (node instanceof SpreadExpr) {
            collectVarRefs(((SpreadExpr) node).getOperand(), refs);
        } else if (node instanceof ErrorPropagationExpr) {
            collectVarRefs(((ErrorPropagationExpr) node).getOperand(), refs);
        }
    }

    /**
     * 收集 HIR 节点中所有赋值目标的变量名（不递归进入嵌套 lambda）。
     */
    private void collectAssignedVarNames(AstNode node, Set<String> result) {
        if (node == null) return;
        if (node instanceof AssignExpr) {
            AssignExpr assign = (AssignExpr) node;
            if (assign.getTarget() instanceof Identifier) {
                result.add(((Identifier) assign.getTarget()).getName());
            }
            collectAssignedVarNames(assign.getValue(), result);
        } else if (node instanceof Block) {
            for (Statement stmt : ((Block) node).getStatements()) collectAssignedVarNames(stmt, result);
        } else if (node instanceof ExpressionStmt) {
            collectAssignedVarNames(((ExpressionStmt) node).getExpression(), result);
        } else if (node instanceof BlockExpr) {
            for (Statement stmt : ((BlockExpr) node).getStatements()) collectAssignedVarNames(stmt, result);
            collectAssignedVarNames(((BlockExpr) node).getResult(), result);
        } else if (node instanceof ConditionalExpr) {
            ConditionalExpr cond = (ConditionalExpr) node;
            collectAssignedVarNames(cond.getCondition(), result);
            collectAssignedVarNames(cond.getThenExpr(), result);
            collectAssignedVarNames(cond.getElseExpr(), result);
        } else if (node instanceof BinaryExpr) {
            collectAssignedVarNames(((BinaryExpr) node).getLeft(), result);
            collectAssignedVarNames(((BinaryExpr) node).getRight(), result);
        } else if (node instanceof UnaryExpr) {
            collectAssignedVarNames(((UnaryExpr) node).getOperand(), result);
        } else if (node instanceof HirCall) {
            collectAssignedVarNames(((HirCall) node).getCallee(), result);
            for (Expression arg : ((HirCall) node).getArgs()) collectAssignedVarNames(arg, result);
        } else if (node instanceof IfStmt) {
            collectAssignedVarNames(((IfStmt) node).getCondition(), result);
            collectAssignedVarNames(((IfStmt) node).getThenBranch(), result);
            collectAssignedVarNames(((IfStmt) node).getElseBranch(), result);
        } else if (node instanceof ReturnStmt) {
            collectAssignedVarNames(((ReturnStmt) node).getValue(), result);
        } else if (node instanceof HirLoop) {
            collectAssignedVarNames(((HirLoop) node).getBody(), result);
        } else if (node instanceof ForStmt) {
            collectAssignedVarNames(((ForStmt) node).getBody(), result);
        } else if (node instanceof CStyleForStmt) {
            CStyleForStmt cfor = (CStyleForStmt) node;
            collectAssignedVarNames(cfor.getInit(), result);
            collectAssignedVarNames(cfor.getCondition(), result);
            collectAssignedVarNames(cfor.getUpdate(), result);
            collectAssignedVarNames(cfor.getBody(), result);
        } else if (node instanceof HirTry) {
            HirTry tryStmt = (HirTry) node;
            collectAssignedVarNames(tryStmt.getTryBlock(), result);
            for (HirTry.CatchClause catchClause : tryStmt.getCatches()) {
                collectAssignedVarNames(catchClause.getBody(), result);
            }
            collectAssignedVarNames(tryStmt.getFinallyBlock(), result);
        } else if (node instanceof HirDeclStmt) {
            HirDecl decl = ((HirDeclStmt) node).getDeclaration();
            if (decl instanceof HirField && ((HirField) decl).hasInitializer()) {
                collectAssignedVarNames(((HirField) decl).getInitializer(), result);
            }
        }
        // 递归进入嵌套 HirLambda body — 检测传递性可变捕获（嵌套闭包修改外层变量）
        if (node instanceof HirLambda) {
            collectAssignedVarNames(((HirLambda) node).getBody(), result);
        }
    }

    private MirLocal findThisLocal(MirBuilder builder) {
        for (MirLocal local : builder.getFunction().getLocals()) {
            if ("this".equals(local.getName()) || "$this".equals(local.getName())) return local;
        }
        return null;
    }

    /** 区分词法实例接收者、接收者 lambda 与脚本调用上下文。 */
    private int lowerThisReceiver(SourceLocation location, MirBuilder builder) {
        if (currentReceiverLambda != null) {
            return receiverLocalIndex;
        }
        MirLocal local = findThisLocal(builder);
        if (local != null) {
            int receiver = local.getIndex();
            String owner = local.getType().getClassName();
            // 生成的普通 lambda 对象不是源代码中的 this；沿捕获链找到词法接收者。
            while (generatedLambdaNames.contains(owner)) {
                String outerOwner = anonymousOuterOwners.get(owner);
                if (outerOwner == null) {
                    break;
                }
                receiver = builder.emitGetField(receiver, "$outer",
                        MirType.ofObject(outerOwner), location);
                owner = outerOwner;
            }
            if (!generatedLambdaNames.contains(owner)) {
                return receiver;
            }
        }
        if (scriptMode) {
            String call;
            if (local != null) {
                call = scriptContextOwner() + "|requireLambdaReceiver|()Ljava/lang/Object;";
            } else {
                call = scriptContextOwner() + "|requireReceiver|()Lcom/novalang/runtime/NovaScriptContext;";
            }
            return builder.emitInvokeStatic(call, new int[0],
                    MirType.ofObject("java/lang/Object"), location);
        }
        throw new IllegalStateException("this requires an enclosing receiver at " + location);
    }

    // ========== 集合高阶函数路由 ==========

    private static final Set<String> COLLECTION_HOF_1 = new HashSet<>(
            Arrays.asList("filter", "map", "forEach", "find", "mapNotNull"));

    private boolean isDataClass(String className) {
        List<HirAnnotation> anns = classAnnotationData.get(className);
        if (anns != null) {
            for (HirAnnotation ann : anns) {
                if ("data".equals(ann.getName())) return true;
            }
        }
        return false;
    }

    private boolean isCollectionHOF(String methodName, int argCount) {
        if (argCount == 1 && COLLECTION_HOF_1.contains(methodName)) return true;
        if (argCount == 2 && "reduce".equals(methodName)) return true;
        return false;
    }

    /**
     * list.filter(lambda) → INVOKESTATIC CollectionOps.filter(list, lambda)
     */
    private int emitCollectionOpsCall(int target, String methodName, int[] lambdaArgs,
                                       MirBuilder builder, SourceLocation loc) {
        String collOpsOwner = "com/novalang/runtime/stdlib/CollectionOps";
        // 构建参数: [target, ...lambdaArgs]
        int[] allArgs = new int[1 + lambdaArgs.length];
        allArgs[0] = target;
        System.arraycopy(lambdaArgs, 0, allArgs, 1, lambdaArgs.length);
        // 描述符: (Object, Object, ...) → Object
        String desc = MethodDescriptor.allObjectDesc(allArgs.length);
        String extra = collOpsOwner + "|" + methodName + "|" + desc;
        return builder.emitInvokeStatic(extra, allArgs,
                MirType.ofObject("java/lang/Object"), loc);
    }

    /**
     * obj.let(lambda) → INVOKESTATIC NovaScopeFunctions.let(obj, lambda)
     */
    private int emitScopeFunctionCall(int target, String methodName, int[] lambdaArgs,
                                       MirBuilder builder, SourceLocation loc) {
        String owner = "com/novalang/runtime/stdlib/NovaScopeFunctions";
        int[] allArgs = new int[1 + lambdaArgs.length];
        allArgs[0] = target;
        System.arraycopy(lambdaArgs, 0, allArgs, 1, lambdaArgs.length);
        String desc = MethodDescriptor.allObjectDesc(allArgs.length);
        String extra = owner + "|" + methodName + "|" + desc;
        return builder.emitInvokeStatic(extra, allArgs,
                MirType.ofObject("java/lang/Object"), loc);
    }

    /**
     * 4+ 参数 lambda 调用（类型为 Object 时）→ INVOKESTATIC LambdaInvoker.invokeN(fn, args...)
     */
    private int emitLambdaInvokerCall(int callee, int[] args,
                                       MirBuilder builder, SourceLocation loc) {
        String owner = "com/novalang/runtime/stdlib/LambdaInvoker";
        String methodName = "invoke" + args.length;
        int[] allArgs = new int[1 + args.length];
        allArgs[0] = callee;
        System.arraycopy(args, 0, allArgs, 1, args.length);
        String desc = MethodDescriptor.allObjectDesc(allArgs.length);
        String extra = owner + "|" + methodName + "|" + desc;
        return builder.emitInvokeStatic(extra, allArgs,
                MirType.ofObject("java/lang/Object"), loc);
    }

    /**
     * i.double() → INVOKESTATIC Bench.double(i)
     * 使用扩展函数的原始类型描述符（避免装箱开销）
     */
    private int emitStdlibExtensionCall(int target, StdlibRegistry.ExtensionMethodInfo info,
                                         int[] callArgs, MirBuilder builder, SourceLocation loc) {
        if (info.isVarargs) {
            int sizeConst = builder.emitConstInt(callArgs.length, loc);
            int packedArgs = builder.emitNewArray(sizeConst, loc);
            for (int index = 0; index < callArgs.length; index++) {
                int indexConst = builder.emitConstInt(index, loc);
                builder.emitIndexSet(packedArgs, indexConst, callArgs[index], loc);
            }
            String extra = info.jvmOwner + "|" + info.jvmMethodName + "|" + info.jvmDescriptor;
            String retDesc = info.jvmDescriptor.substring(info.jvmDescriptor.indexOf(')') + 1);
            MirType retType = descriptorToMirType(retDesc);
            return builder.emitInvokeStatic(extra, new int[]{target, packedArgs}, retType, loc);
        }
        // 参数: [receiver, ...callArgs]
        int[] allArgs = new int[1 + callArgs.length];
        allArgs[0] = target;
        System.arraycopy(callArgs, 0, allArgs, 1, callArgs.length);
        String extra = info.jvmOwner + "|" + info.jvmMethodName + "|" + info.jvmDescriptor;
        String retDesc = info.jvmDescriptor.substring(info.jvmDescriptor.indexOf(')') + 1);
        MirType retType = descriptorToMirType(retDesc);
        return builder.emitInvokeStatic(extra, allArgs, retType, loc);
    }

    private int emitExtensionCall(int target, String methodName, int[] callArgs,
                                   MirBuilder builder, SourceLocation loc) {
        String extOwner = extensionMethods.get(methodName);
        // 参数: [receiver, ...callArgs]
        int[] allArgs = new int[1 + callArgs.length];
        allArgs[0] = target;
        System.arraycopy(callArgs, 0, allArgs, 1, callArgs.length);
        // 使用预计算的原始类型描述符
        String desc = extensionDescriptors.get(methodName);
        if (desc == null) {
            // 回退: 全 Object 描述符
            desc = MethodDescriptor.allObjectDesc(allArgs.length);
        }
        String extra = extOwner + "|" + methodName + "|" + desc;
        // 推断返回类型
        String retDesc = desc.substring(desc.indexOf(')') + 1);
        MirType retType = descriptorToMirType(retDesc);
        return builder.emitInvokeStatic(extra, allArgs, retType, loc);
    }

    /**
     * 从 HIR 函数声明构建类型化 JVM 方法描述符。
     * 原始类型参数/返回值使用 I/J/D/F/Z，引用类型使用 Ljava/lang/Object;。
     */
    private String buildHirMethodDescriptor(HirFunction func) {
        List<MirType> paramTypes = new ArrayList<>();
        for (HirParam p : func.getParams()) {
            // vararg 参数运行时是 List，描述符用 Object
            if (p.isVararg()) {
                paramTypes.add(MirType.ofObject("java/lang/Object"));
            } else {
                paramTypes.add(hirTypeToMir(p.getType()));
            }
        }
        MirType ret;
        if (func.getReturnType() != null) {
            ret = hirTypeToMir(func.getReturnType());
        } else if (func.getBody() != null) {
            // block body 可能包含显式 return value 语句
            ret = MirType.ofObject("java/lang/Object");
        } else {
            ret = MirType.ofVoid();
        }
        return MethodDescriptor.of(paramTypes, ret).toJvmDescriptorIntOnly();
    }

    /** 同名重载的公开入口使用精确参数描述符，返回值仍统一为 Object。 */
    private String buildHirOverloadDescriptor(HirFunction func) {
        StringBuilder descriptor = new StringBuilder("(");
        for (HirParam parameter : func.getParams()) {
            if (parameter.isVararg()) {
                descriptor.append("Ljava/lang/Object;");
            } else {
                descriptor.append(hirTypeToMir(parameter.getType()).getFieldDescriptor());
            }
        }
        descriptor.append(")Ljava/lang/Object;");
        return descriptor.toString();
    }

    /**
     * 查找 Nova 类方法的类型化描述符，未找到则回退到全 Object 描述符。
     */
    private String lookupNovaMethodDesc(String owner, String methodName, int[] args, MirBuilder builder) {
        List<String> candidates = lookupNovaMethodOverloadsInherited(owner, methodName);
        if (candidates == null || new HashSet<String>(candidates).size() < 2) {
            return lookupNovaMethodDesc(owner, methodName, args.length);
        }
        String selected = null;
        int bestScore = Integer.MIN_VALUE;
        for (String candidate : candidates) {
            int score = scoreNovaMethodOverload(candidate, args, builder);
            if (score > bestScore) {
                selected = candidate;
                bestScore = score;
            }
        }
        if (selected == null || bestScore == Integer.MIN_VALUE) {
            return lookupNovaMethodDesc(owner, methodName, args.length);
        }
        return selected;
    }

    private List<String> lookupNovaMethodOverloadsInherited(String owner, String methodName) {
        String current = owner;
        while (current != null) {
            Map<String, List<String>> classOverloads = novaMethodOverloadDescs.get(current);
            if (classOverloads != null) {
                List<String> overloads = classOverloads.get(methodName);
                if (overloads != null) {
                    return overloads;
                }
            }
            current = classSuperClass.get(current);
        }
        return null;
    }

    private int scoreNovaMethodOverload(String descriptor, int[] args, MirBuilder builder) {
        Type[] expected = Type.getArgumentTypes(descriptor);
        if (expected.length != args.length) {
            return Integer.MIN_VALUE;
        }
        int score = 0;
        for (int index = 0; index < args.length; index++) {
            MirType actual = MirType.ofObject("java/lang/Object");
            if (args[index] >= 0 && args[index] < builder.getFunction().getLocals().size()) {
                actual = builder.getFunction().getLocals().get(args[index]).getType();
            }
            Type parameter = expected[index];
            if (actual.getKind() == MirType.Kind.INT) {
                if (parameter.getSort() == Type.INT || "java/lang/Integer".equals(parameter.getInternalName())) {
                    score += 8;
                    continue;
                }
                if (parameter.getSort() == Type.OBJECT && "java/lang/Object".equals(parameter.getInternalName())) {
                    score += 1;
                    continue;
                }
                return Integer.MIN_VALUE;
            }
            if (actual.getKind() == MirType.Kind.OBJECT) {
                String actualName = actual.getClassName();
                if (parameter.getSort() == Type.OBJECT) {
                    String expectedName = parameter.getInternalName();
                    if (actualName != null && actualName.equals(expectedName)) {
                        score += 8;
                        continue;
                    }
                    if ("java/lang/Object".equals(expectedName)) {
                        score += 1;
                        continue;
                    }
                }
                if (actualName == null || "java/lang/Object".equals(actualName)) {
                    score += 1;
                    continue;
                }
            }
            return Integer.MIN_VALUE;
        }
        return score;
    }

    private String lookupNovaMethodDesc(String owner, String methodName, int argCount) {
        String desc = lookupNovaMethodDescInherited(owner, methodName);
        return desc != null ? desc : MethodDescriptor.allObjectDesc(argCount);
    }

    /**
     * 沿继承链查找参数个数恰好为 argCount 的方法入口描述符。
     * <p>入口候选同时包含已声明重载与自动生成的默认参数桥接入口。</p>
     *
     * @param owner 接收者类型（JVM 内部名）
     * @param methodName 方法名
     * @param argCount 当前调用实际压入的实参个数
     * @return 精确元数的入口描述符，未找到时返回 null
     */
    private String findExactArityDescriptor(String owner, String methodName, int argCount) {
        String current = owner;
        while (current != null) {
            Map<String, List<String>> classOverloads = novaMethodOverloadDescs.get(current);
            if (classOverloads != null) {
                List<String> overloads = classOverloads.get(methodName);
                if (overloads != null) {
                    for (String descriptor : overloads) {
                        if (countDescParams(descriptor) == argCount) {
                            return descriptor;
                        }
                    }
                }
            }
            current = classSuperClass.get(current);
        }
        return null;
    }

    /**
     * 保证方法入口描述符的参数个数与调用点压入的实参个数一致。
     * <p>按方法名登记的入口是全参数入口，省略默认实参的调用必须改走精确元数的入口（默认参数桥接入口），
     * 否则调用点少压实参、方法又被声明为更多形参时，生成的字节码无法通过 JVM 校验。</p>
     *
     * @param owner 接收者类型（JVM 内部名）
     * @param methodName 方法名
     * @param descriptor 当前选中的入口描述符
     * @param argCount 当前调用实际压入的实参个数
     * @return 与实参个数匹配的入口描述符；没有精确元数入口时保持原描述符
     */
    private String ensureDescriptorArity(String owner, String methodName, String descriptor, int argCount) {
        if (descriptor != null && countDescParams(descriptor) == argCount) {
            return descriptor;
        }
        String exact = findExactArityDescriptor(owner, methodName, argCount);
        return exact != null ? exact : descriptor;
    }

    /** 沿继承链查找方法描述符（不包含回退），用于 override 描述符修复 */
    private String lookupNovaMethodDescInherited(String owner, String methodName) {
        String cacheKey = owner + "#" + methodName;
        String cached = inheritedDescCache.get(cacheKey);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        String result = walkInheritanceForDesc(owner, methodName);
        inheritedDescCache.put(cacheKey, result != null ? result : "");
        return result;
    }

    private String walkInheritanceForDesc(String owner, String methodName) {
        String current = owner;
        while (current != null) {
            Map<String, String> classDescs = novaMethodDescs.get(current);
            if (classDescs != null) {
                String desc = classDescs.get(methodName);
                if (desc != null) return desc;
            }
            // 查实现的接口（默认方法）
            List<String> ifaces = classInterfaceMap.get(current);
            if (ifaces != null) {
                for (String iface : ifaces) {
                    Map<String, String> ifaceDescs = novaMethodDescs.get(iface);
                    if (ifaceDescs != null) {
                        String desc = ifaceDescs.get(methodName);
                        if (desc != null) return desc;
                    }
                }
            }
            current = classSuperClass.get(current);
        }
        return null;
    }

    /**
     * 获取 Nova 方法声明中的返回类型。
     * 引用类型在 JVM 方法描述符中会被擦除为 Object，因此调用端必须从 HIR 声明恢复类型，
     * 不能把 Object 一律推断成 owner。
     */
    private MirType lookupNovaMethodReturnTypeInherited(String owner, String methodName) {
        String current = owner;
        while (current != null) {
            Map<String, MirType> classReturnTypes = novaMethodReturnTypes.get(current);
            if (classReturnTypes != null) {
                MirType returnType = classReturnTypes.get(methodName);
                if (returnType != null) {
                    return returnType;
                }
            }
            List<String> ifaces = classInterfaceMap.get(current);
            if (ifaces != null) {
                for (String iface : ifaces) {
                    Map<String, MirType> interfaceReturnTypes = novaMethodReturnTypes.get(iface);
                    if (interfaceReturnTypes != null) {
                        MirType returnType = interfaceReturnTypes.get(methodName);
                        if (returnType != null) {
                            return returnType;
                        }
                    }
                }
            }
            current = classSuperClass.get(current);
        }
        return null;
    }

    private MirType inferNovaMethodReturnType(String owner, String methodName, String descriptor) {
        String returnDescriptor = descriptor.substring(descriptor.indexOf(')') + 1);
        MirType descriptorReturnType = descriptorToMirType(returnDescriptor);
        if (descriptorReturnType.getKind() != MirType.Kind.OBJECT
                || !"java/lang/Object".equals(descriptorReturnType.getClassName())) {
            return descriptorReturnType;
        }
        MirType declaredReturnType = lookupNovaMethodReturnTypeInherited(owner, methodName);
        if (declaredReturnType != null) {
            return declaredReturnType;
        }
        // 未声明返回类型的 Nova 方法会使用 Object 描述符。不能把它猜成接收者类型，
        // 否则 `val values = keys(...)` 这类调用会被错误地传播成 owner，随后对 values
        // 的成员调用会在字节码中把实际集合强制转换为单例对象。
        return descriptorReturnType;
    }

    /**
     * 推断编译器合成方法的精确返回类型。
     *
     * <p>运行时字节码中，{@code @builder} 的 fluent setter、{@code build()} 以及
     * {@code @data} 的 {@code copy()} 为了统一调用约定使用 {@code Object} 返回描述符。
     * 这些方法的返回对象由编译器生成，类型在 lowering 阶段可以无歧义确定；若将其传播为
     * {@code Object}，后续的字段访问、{@code componentN()} 调用和解构声明会失去静态分派。
     * 此方法仅处理已注册类的合成方法，普通未声明返回类型的方法仍保持 {@code Object}，
     * 防止将单例对象的方法返回值错误地推断为接收者类型。</p>
     *
     * @param owner 接收者的 JVM 内部类名
     * @param methodName 被调用的方法名
     * @param argumentCount 调用实参数量
     * @return 合成方法的精确返回类型；不是已知合成方法时返回 {@code null}
     */
    private MirType inferCompilerGeneratedMethodReturnType(String owner, String methodName,
                                                           int argumentCount) {
        if (owner == null) {
            return null;
        }

        if (owner.endsWith("$Builder")) {
            String targetClass = owner.substring(0, owner.length() - "$Builder".length());
            if (!classNames.contains(targetClass)) {
                return null;
            }

            if ("build".equals(methodName) && argumentCount == 0) {
                return MirType.ofObject(targetClass);
            }

            Set<String> targetFields = classFieldNames.get(targetClass);
            if (argumentCount == 1 && targetFields != null && targetFields.contains(methodName)) {
                return MirType.ofObject(owner);
            }
            return null;
        }

        if (!"copy".equals(methodName) || !isDataClass(owner)) {
            return null;
        }

        HirFunction constructor = classConstructorDecls.get(owner);
        if (constructor == null || constructor.getParams().size() != argumentCount) {
            return null;
        }
        return MirType.ofObject(owner);
    }

    /** 检查继承链是否完整可达（所有父类的方法信息都在当前 lowering 中可用） */
    private boolean isInheritanceChainComplete(String owner) {
        String current = owner;
        while (current != null) {
            if (!novaMethodDescs.containsKey(current)) return false;
            current = classSuperClass.get(current);
        }
        return true;
    }

    /**
     * 为静态方法构建原始类型描述符：原始类型参数/返回值使用 I/J/D/F/Z，其余使用 Object。
     */
    private String buildNativeStaticDescriptor(MirFunction func) {
        return MethodDescriptor.fromMirFunction(func).toJvmDescriptorIntOnly();
    }

    private MirType descriptorToMirType(String desc) {
        switch (desc) {
            case "I": return MirType.ofInt();
            case "J": return MirType.ofLong();
            case "F": return MirType.ofFloat();
            case "D": return MirType.ofDouble();
            case "Z": return MirType.ofBoolean();
            case "V": return MirType.ofVoid();
            default:
                if (desc.startsWith("[")) {
                    return MirType.ofObject(desc);
                }
                if (desc.startsWith("L") && desc.endsWith(";")) {
                    return MirType.ofObject(desc.substring(1, desc.length() - 1));
                }
                return MirType.ofObject("java/lang/Object");
        }
    }

    private BinaryOp mapBinaryOp(BinaryExpr.BinaryOp op) {
        switch (op) {
            case ADD: return BinaryOp.ADD;
            case SUB: return BinaryOp.SUB;
            case MUL: return BinaryOp.MUL;
            case DIV: return BinaryOp.DIV;
            case MOD: return BinaryOp.MOD;
            case EQ: return BinaryOp.EQ;
            case NE: return BinaryOp.NE;
            case LT: return BinaryOp.LT;
            case GT: return BinaryOp.GT;
            case LE: return BinaryOp.LE;
            case GE: return BinaryOp.GE;
            case AND: return BinaryOp.AND;
            case OR: return BinaryOp.OR;
            case SHL: return BinaryOp.SHL;
            case SHR: return BinaryOp.SHR;
            case USHR: return BinaryOp.USHR;
            case BAND: return BinaryOp.BAND;
            case BOR: return BinaryOp.BOR;
            case BXOR: return BinaryOp.BXOR;
            case REF_EQ: return BinaryOp.REF_EQ;
            case REF_NE: return BinaryOp.REF_NE;
            default: return BinaryOp.ADD;
        }
    }

    /**
     * 在类实现的接口中查找方法，返回包含该方法的接口名或 null。
     */
    private String findMethodInInterfaces(String className, String methodName) {
        List<String> ifaces = classInterfaceMap.get(className);
        if (ifaces == null) return null;
        for (String iface : ifaces) {
            Map<String, String> ifaceDescs = novaMethodDescs.get(iface);
            if (ifaceDescs != null && ifaceDescs.containsKey(methodName)) {
                return iface;
            }
        }
        return null;
    }

    /**
     * 检查 Nova 类（含继承链）是否注册了指定方法。
     * 用于运算符重载等场景，避免对未定义运算符方法的类错误地生成重载调用。
     */
    private boolean hasNovaMethod(String owner, String methodName) {
        return lookupNovaMethodDescInherited(owner, methodName) != null;
    }

    /**
     * 判断 owner 是否已由当前 Nova 编译单元声明或注册。
     *
     * <p>这些类型在当前编译尚未输出字节码时不可能由宿主 ClassLoader 加载；继续按
     * Java 类型探测只会对每个默认包前缀制造一次失败的 Class.forName。</p>
     */
    private boolean isKnownNovaType(String owner) {
        return classNames.contains(owner)
                || objectNames.contains(owner)
                || interfaceNames.contains(owner)
                || externalTypeNames.contains(owner)
                || enumClassNames.contains(owner);
    }

    /**
     * 判断名称是否指向当前编译单元或依赖模块中已声明的 Nova 类型。
     *
     * <p>HIR 中类型名可能使用点号或斜杠格式，简单名还可能属于当前包。
     * 这些名称在宿主 ClassLoader 中通常不存在，不能反复进入 Java 类型探测。</p>
     */
    private boolean isKnownNovaTypeName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        if (isKnownNovaType(name)) {
            return true;
        }
        String internalName = name.replace('.', '/');
        if (!internalName.equals(name) && isKnownNovaType(internalName)) {
            return true;
        }
        if (name.indexOf('/') < 0 && name.indexOf('.') < 0) {
            return isKnownNovaType(localClassInternalName(name));
        }
        return false;
    }

    private String localClassInternalName(String simpleName) {
        if (simpleName == null || simpleName.indexOf('/') >= 0) {
            return simpleName;
        }
        return currentPackagePrefix + simpleName;
    }

    private String resolveKnownNovaClassInternalName(String name) {
        if (name == null) {
            return null;
        }
        if (classNames.contains(name)) {
            return name;
        }
        String localName = localClassInternalName(name);
        if (classNames.contains(localName)) {
            return localName;
        }
        return null;
    }

    /** 为当前编译单元的全部 Nova 类型建立与声明顺序无关的类型表。 */
    private void predeclareNovaTypes(HirModule hirModule) {
        for (HirDecl declaration : hirModule.getDeclarations()) {
            if (!(declaration instanceof HirClass)) {
                continue;
            }
            HirClass hirClass = (HirClass) declaration;
            String name = localClassInternalName(hirClass.getName());
            classNames.add(name);
            unemittedNovaTypeNames.add(name);
            if (hirClass.getClassKind() == ClassKind.OBJECT) {
                objectNames.add(name);
            }
            if (hirClass.getClassKind() == ClassKind.INTERFACE) {
                interfaceNames.add(name);
            }
            if (hirClass.getClassKind() == ClassKind.ENUM) {
                enumClassNames.add(name);
            }
        }
    }

    /**
     * 注册本轮 lowering 生成的类，并标记为尚未输出。
     *
     * <p>Java 重载解析发生在字节码生成之前，因此这些类不可能由宿主 ClassLoader
     * 找到。保留独立集合，避免影响 Nova 方法分派，也不阻断已输出外部模块类型的
     * 正常 Java 类型解析。</p>
     */
    private void addGeneratedClass(MirClass generatedClass) {
        additionalClasses.add(generatedClass);
        unemittedNovaTypeNames.add(generatedClass.getName());
    }

    /**
     * 检测 Java.type("className") 调用模式，返回类名或 null。
     */
    /**
     * 从 MemberExpr 链提取限定名（如 java.lang.StringBuilder）。
     * 仅当链从 Identifier 开始时返回非 null。
     */
    private String extractQualifiedName(Expression expr) {
        if (!(expr instanceof MemberExpr)) return null;
        java.util.List<String> parts = new java.util.ArrayList<>();
        Expression current = expr;
        while (current instanceof MemberExpr) {
            MemberExpr fa = (MemberExpr) current;
            parts.add(fa.getMember());
            current = fa.getTarget();
        }
        if (!(current instanceof Identifier)) return null;
        String root = ((Identifier) current).getName();
        // 仅对已知 Java 包根名尝试解析（避免误判 Nova 对象链）
        if (!"java".equals(root) && !"javax".equals(root) && !"com".equals(root)
                && !"org".equals(root) && !"net".equals(root) && !"io".equals(root)) {
            return null;
        }
        StringBuilder sb = new StringBuilder(root);
        for (int i = parts.size() - 1; i >= 0; i--) {
            sb.append('.').append(parts.get(i));
        }
        return sb.toString();
    }

    /**
     * 从表达式中提取 javaClass("className") 的字面类名。
     * 返回 "java.lang.Integer" 或 null（非 javaClass 调用或非字面参数）。
     */
    /** 将注解参数中的字面量表达式求值为 Java 值 */
    private Object evalConstantExpr(Expression expr) {
        if (expr instanceof Literal) {
            return ((Literal) expr).getValue();
        }
        // 非字面量：返回表达式的字符串表示
        return expr.toString();
    }

    private String extractJavaClassName(Expression expr) {
        if (!(expr instanceof HirCall)) return null;
        HirCall call = (HirCall) expr;
        if (!(call.getCallee() instanceof Identifier)) return null;
        if (!"javaClass".equals(((Identifier) call.getCallee()).getName())) return null;
        if (call.getArgs().size() != 1) return null;
        Expression arg = call.getArgs().get(0);
        if (arg instanceof Literal && ((Literal) arg).getKind() == LiteralKind.STRING) {
            return (String) ((Literal) arg).getValue();
        }
        return null;
    }

    private String extractJavaTypeClassName(HirCall call) {
        if (!(call.getCallee() instanceof MemberExpr)) return null;
        MemberExpr fa = (MemberExpr) call.getCallee();
        if (!(fa.getTarget() instanceof Identifier)) return null;
        if (!"Java".equals(((Identifier) fa.getTarget()).getName())) return null;
        if (!"type".equals(fa.getMember())) return null;
        if (call.getArgs().size() != 1) return null;
        Expression arg = call.getArgs().get(0);
        if (arg instanceof Literal && ((Literal) arg).getKind() == LiteralKind.STRING) {
            return (String) ((Literal) arg).getValue();
        }
        return null;
    }

    private static boolean hasAnnotation(List<HirAnnotation> annotations, String... names) {
        if (annotations == null || annotations.isEmpty()) return false;
        for (HirAnnotation ann : annotations) {
            String annName = ann.getName();
            for (String name : names) {
                if (name.equalsIgnoreCase(annName)) return true;
            }
        }
        return false;
    }

}
