package com.novalang.ir;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("Lambda 捕获与块级词法作用域回归测试")
class LambdaCaptureScopeTest {

    @Test
    @DisplayName("同函数多个兄弟 if 块声明同名 val 并被各自 Lambda 捕获时应绑定各自槽位")
    void testSiblingIfBlocksCaptureSameNamedVal() throws Exception {
        String source = ""
                + "object Test {\n"
                + "    var generation: Long = 1L\n"
                + "    fun run(branch: Int): Any? {\n"
                + "        if (branch == 1) {\n"
                + "            val activeGen = generation\n"
                + "            val fn = { activeGen }\n"
                + "            return fn()\n"
                + "        }\n"
                + "        if (branch == 2) {\n"
                + "            val activeGen = generation + 10L\n"
                + "            val fn = { activeGen }\n"
                + "            return fn()\n"
                + "        }\n"
                + "        if (branch == 3) {\n"
                + "            val activeGen = generation + 20L\n"
                + "            val fn = { activeGen }\n"
                + "            return fn()\n"
                + "        }\n"
                + "        return -1L\n"
                + "    }\n"
                + "}\n";
        NovaIrCompiler compiler = new NovaIrCompiler();
        Map<String, Class<?>> loaded = compiler.compileAndLoad(source, "sibling_val_capture.nova");
        Class<?> clazz = loaded.get("Test");
        Object inst = clazz.getField("INSTANCE").get(null);
        Method run = clazz.getDeclaredMethod("run", int.class);

        assertEquals(1L, run.invoke(inst, 1), "分支 1 捕获的 activeGen 应为 1L");
        assertEquals(11L, run.invoke(inst, 2), "分支 2 捕获的 activeGen 应为 11L（不应错绑分支 1 的未初始化槽位）");
        assertEquals(21L, run.invoke(inst, 3), "分支 3 捕获的 activeGen 应为 21L（不应错绑分支 1 的未初始化槽位）");
    }

    @Test
    @DisplayName("同函数多个兄弟 if 块声明同名 var 并在 Lambda 中修改时不应共享或错绑 box 槽位")
    void testSiblingIfBlocksCaptureSameNamedMutableVar() throws Exception {
        String source = ""
                + "object Test {\n"
                + "    fun run(branch: Int): Any? {\n"
                + "        if (branch == 1) {\n"
                + "            var count = 10\n"
                + "            val inc = {\n"
                + "                count = count + 1\n"
                + "                count\n"
                + "            }\n"
                + "            return inc()\n"
                + "        }\n"
                + "        if (branch == 2) {\n"
                + "            var count = 20\n"
                + "            val inc = {\n"
                + "                count = count + 2\n"
                + "                count\n"
                + "            }\n"
                + "            return inc()\n"
                + "        }\n"
                + "        return -1\n"
                + "    }\n"
                + "}\n";
        NovaIrCompiler compiler = new NovaIrCompiler();
        Map<String, Class<?>> loaded = compiler.compileAndLoad(source, "sibling_var_capture.nova");
        Class<?> clazz = loaded.get("Test");
        Object inst = clazz.getField("INSTANCE").get(null);
        Method run = clazz.getDeclaredMethod("run", int.class);

        assertEquals(11, run.invoke(inst, 1), "分支 1 可变捕获应递增至 11");
        assertEquals(22, run.invoke(inst, 2), "分支 2 可变捕获应独立装箱并递增至 22");
    }

    @Test
    @DisplayName("内层块遮蔽同名局部变量后，离开块时外层读写与 Lambda 捕获均应恢复绑定外层变量")
    void testInnerBlockShadowingRestoresOuterBindingAfterBlockExit() throws Exception {
        String source = ""
                + "object Test {\n"
                + "    fun run(enterInner: Int): Any? {\n"
                + "        val tag = \"outer\"\n"
                + "        var innerSeen: Any? = null\n"
                + "        if (enterInner != 0) {\n"
                + "            val tag = \"inner\"\n"
                + "            val innerFn = { tag }\n"
                + "            innerSeen = innerFn()\n"
                + "        }\n"
                + "        val outerFn = { tag }\n"
                + "        return \"${innerSeen}:${tag}:${outerFn()}\"\n"
                + "    }\n"
                + "}\n";
        NovaIrCompiler compiler = new NovaIrCompiler();
        Map<String, Class<?>> loaded = compiler.compileAndLoad(source, "shadow_restore.nova");
        Class<?> clazz = loaded.get("Test");
        Object inst = clazz.getField("INSTANCE").get(null);
        Method run = clazz.getDeclaredMethod("run", int.class);

        assertEquals("inner:outer:outer", run.invoke(inst, 1), "进入内层块后外层仍应读取并捕获 outer");
        assertEquals("null:outer:outer", run.invoke(inst, 0), "未进入内层块时外层不应错读未初始化的 inner 槽位");
    }

    @Test
    @DisplayName("嵌套 Lambda 捕获兄弟块同名局部变量应传递绑定当前块槽位")
    void testNestedLambdaCapturesSiblingBlockLocal() throws Exception {
        String source = ""
                + "object Test {\n"
                + "    fun run(branch: Int): Any? {\n"
                + "        if (branch == 1) {\n"
                + "            val label = \"first\"\n"
                + "            val outer = {\n"
                + "                val inner = { label }\n"
                + "                inner()\n"
                + "            }\n"
                + "            return outer()\n"
                + "        }\n"
                + "        if (branch == 2) {\n"
                + "            val label = \"second\"\n"
                + "            val outer = {\n"
                + "                val inner = { label }\n"
                + "                inner()\n"
                + "            }\n"
                + "            return outer()\n"
                + "        }\n"
                + "        return \"none\"\n"
                + "    }\n"
                + "}\n";
        NovaIrCompiler compiler = new NovaIrCompiler();
        Map<String, Class<?>> loaded = compiler.compileAndLoad(source, "nested_sibling_capture.nova");
        Class<?> clazz = loaded.get("Test");
        Object inst = clazz.getField("INSTANCE").get(null);
        Method run = clazz.getDeclaredMethod("run", int.class);

        assertEquals("first", run.invoke(inst, 1));
        assertEquals("second", run.invoke(inst, 2));
    }

    @Test
    @DisplayName("前序兄弟块声明的局部变量不应泄漏并错误遮蔽后续分支中 Lambda 对对象字段的访问")
    void testSiblingLocalDoesNotLeakIntoLaterBranchFieldCapture() throws Exception {
        String source = ""
                + "object Test {\n"
                + "    val label: String = \"field-value\"\n"
                + "    fun run(branch: Int): Any? {\n"
                + "        if (branch == 1) {\n"
                + "            val label = \"local-branch-1\"\n"
                + "            val fn = { label }\n"
                + "            return fn()\n"
                + "        }\n"
                + "        if (branch == 2) {\n"
                + "            val fn = { label }\n"
                + "            return fn()\n"
                + "        }\n"
                + "        return \"none\"\n"
                + "    }\n"
                + "}\n";
        NovaIrCompiler compiler = new NovaIrCompiler();
        Map<String, Class<?>> loaded = compiler.compileAndLoad(source, "sibling_no_field_leak.nova");
        Class<?> clazz = loaded.get("Test");
        Object inst = clazz.getField("INSTANCE").get(null);
        Method run = clazz.getDeclaredMethod("run", int.class);

        assertEquals("local-branch-1", run.invoke(inst, 1));
        assertEquals("field-value", run.invoke(inst, 2), "分支 2 未声明局部 label，Lambda 应读取对象字段 field-value");
    }
}
