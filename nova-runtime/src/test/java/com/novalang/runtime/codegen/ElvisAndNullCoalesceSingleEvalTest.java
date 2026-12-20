package com.novalang.runtime.codegen;

import com.novalang.ir.NovaIrCompiler;
import com.novalang.runtime.NovaScriptContext;
import com.novalang.runtime.NovaValue;
import com.novalang.runtime.interpreter.Interpreter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 验证 Elvis `?:` 与空合并赋值 `??=` 在编译模式、脚本模式与解释模式下均严格单次求值左侧/接收者/下标，
 * 且非空时短路右侧不产生多余副作用。
 */
@DisplayName("Elvis ?: 与 ??= 单次求值回归测试")
public class ElvisAndNullCoalesceSingleEvalTest {

    private Object compileObjectRun(String code) throws Exception {
        NovaIrCompiler compiler = new NovaIrCompiler();
        Map<String, Class<?>> loaded = compiler.compileAndLoad(code, "elvis_single_eval.nova");
        Class<?> testClass = loaded.get("Test");
        assertNotNull(testClass);
        Object instance = testClass.getField("INSTANCE").get(null);
        Method run = testClass.getDeclaredMethod("run");
        run.setAccessible(true);
        return run.invoke(instance);
    }

    private Object compileScriptRun(String code) throws Exception {
        NovaIrCompiler compiler = new NovaIrCompiler();
        compiler.setScriptMode(true);
        Map<String, Class<?>> loaded = compiler.compileAndLoad(code, "elvis_script.nova");
        Class<?> module = loaded.get("$Module");
        assertNotNull(module);
        Method main = module.getDeclaredMethod("main");
        main.setAccessible(true);
        NovaScriptContext.init(new HashMap<>());
        try {
            return main.invoke(null);
        } finally {
            NovaScriptContext.clear();
        }
    }

    private String interpRun(String code) {
        NovaValue result = new Interpreter().eval(code, "elvis_interp.nova");
        return result.asString();
    }

    private void assertAllModes(String declarations, String body, String expected) throws Exception {
        String objectCode = declarations + "\nobject Test {\n    fun run(): Any {\n" + body + "\n    }\n}\n";
        String scriptCode = declarations + "\nfun runEntry(): Any {\n" + body + "\n}\nrunEntry()\n";
        assertEquals(expected, String.valueOf(compileObjectRun(objectCode)), "编译模式（object）");
        assertEquals(expected, String.valueOf(compileScriptRun(scriptCode)), "编译模式（script）");
        assertEquals(expected, interpRun(scriptCode), "解释模式");
    }

    @Test
    @DisplayName("NL-03 复现：host.create() as? CreatedView ?: error(...) 左侧仅求值一次")
    void safeCastWithElvisEvaluatesLeftOnce() throws Exception {
        String decls = ""
                + "class CreatedView(val tag: String)\n"
                + "class OtherView\n"
                + "class Host {\n"
                + "    var calls = 0\n"
                + "    var fallbacks = 0\n"
                + "    fun createView(): Any {\n"
                + "        calls += 1\n"
                + "        return CreatedView(\"ok\")\n"
                + "    }\n"
                + "    fun createOther(): Any {\n"
                + "        calls += 1\n"
                + "        return OtherView()\n"
                + "    }\n"
                + "    fun fallback(): CreatedView {\n"
                + "        fallbacks += 1\n"
                + "        return CreatedView(\"fb\")\n"
                + "    }\n"
                + "}\n";
        String body = ""
                + "val h1 = Host()\n"
                + "val v1 = h1.createView() as? CreatedView ?: h1.fallback()\n"
                + "val h2 = Host()\n"
                + "val v2 = h2.createOther() as? CreatedView ?: h2.fallback()\n"
                + "return \"${v1.tag}:${h1.calls}:${h1.fallbacks}|${v2.tag}:${h2.calls}:${h2.fallbacks}\"";
        assertAllModes(decls, body, "ok:1:0|fb:1:1");
    }

    @Test
    @DisplayName("链式 Elvis 仅对必要分支求值一次且不指数展开")
    void chainedElvisEvaluatesEachStepAtMostOnce() throws Exception {
        String decls = ""
                + "class Probe {\n"
                + "    var aCalls = 0\n"
                + "    var bCalls = 0\n"
                + "    var cCalls = 0\n"
                + "    var dCalls = 0\n"
                + "    fun stepNullA(): String? { aCalls += 1; return null }\n"
                + "    fun stepNullB(): String? { bCalls += 1; return null }\n"
                + "    fun stepHitC(): String? { cCalls += 1; return \"C\" }\n"
                + "    fun stepUnusedD(): String { dCalls += 1; return \"D\" }\n"
                + "}\n";
        String body = ""
                + "val p = Probe()\n"
                + "val res = p.stepNullA() ?: p.stepNullB() ?: p.stepHitC() ?: p.stepUnusedD()\n"
                + "return \"$res:${p.aCalls}:${p.bCalls}:${p.cCalls}:${p.dCalls}\"";
        assertAllModes(decls, body, "C:1:1:1:0");
    }

    @Test
    @DisplayName("成员属性 ??= 接收者只求值一次且非空时短路右侧不回写")
    void memberNullCoalesceAssignEvaluatesReceiverOnceAndShortCircuits() throws Exception {
        String decls = ""
                + "class Holder {\n"
                + "    var prop: String? = null\n"
                + "    var recvCalls = 0\n"
                + "    var rhsCalls = 0\n"
                + "    fun acquire(): Holder {\n"
                + "        recvCalls += 1\n"
                + "        return this\n"
                + "    }\n"
                + "    fun compute(v: String): String {\n"
                + "        rhsCalls += 1\n"
                + "        return v\n"
                + "    }\n"
                + "}\n";
        String body = ""
                + "val h = Holder()\n"
                + "val r1 = h.acquire().prop ??= h.compute(\"first\")\n"
                + "val r2 = h.acquire().prop ??= h.compute(\"second\")\n"
                + "return \"$r1:$r2:${h.prop}:${h.recvCalls}:${h.rhsCalls}\"";
        assertAllModes(decls, body, "first:first:first:2:1");
    }

    @Test
    @DisplayName("索引 ??= 容器与下标均只求值一次且非空时短路右侧")
    void indexNullCoalesceAssignEvaluatesContainerAndIndexOnce() throws Exception {
        String decls = ""
                + "class Box {\n"
                + "    val list: List<String?> = mutableListOf<String?>(\"seed\", null)\n"
                + "    var listCalls = 0\n"
                + "    var idxCalls = 0\n"
                + "    var rhsCalls = 0\n"
                + "    fun getList(): List<String?> {\n"
                + "        listCalls += 1\n"
                + "        return list\n"
                + "    }\n"
                + "    fun getIndex(): Int {\n"
                + "        idxCalls += 1\n"
                + "        return 1\n"
                + "    }\n"
                + "    fun makeVal(v: String): String {\n"
                + "        rhsCalls += 1\n"
                + "        return v\n"
                + "    }\n"
                + "}\n";
        String body = ""
                + "val b = Box()\n"
                + "val r1 = b.getList()[b.getIndex()] ??= b.makeVal(\"v1\")\n"
                + "val r2 = b.getList()[b.getIndex()] ??= b.makeVal(\"v2\")\n"
                + "return \"$r1:$r2:${b.list[1]}:${b.listCalls}:${b.idxCalls}:${b.rhsCalls}\"";
        assertAllModes(decls, body, "v1:v1:v1:2:2:1");
    }

    @Test
    @DisplayName("Lambda 捕获外层可变局部变量使用 ??= 正确装箱更新")
    void lambdaMutatingCapturedVarViaNullCoalesceAssign() throws Exception {
        String decls = "";
        String body = ""
                + "var captured: String? = null\n"
                + "var rhsCount = 0\n"
                + "val fn = {\n"
                + "    captured ??= {\n"
                + "        rhsCount += 1\n"
                + "        \"lazy\"\n"
                + "    }()\n"
                + "}\n"
                + "val a = fn()\n"
                + "val b = fn()\n"
                + "return \"$a:$b:$captured:$rhsCount\"";
        assertAllModes(decls, body, "lazy:lazy:lazy:1");
    }

    @Test
    @DisplayName("顶层脚本语句中的 ?: 与 ??= 正常工作且不泄露临时变量")
    void topLevelScriptElvisAndNullCoalesce() throws Exception {
        String script = ""
                + "var calls = 0\n"
                + "fun make(): String? { calls += 1; return \"top\" }\n"
                + "val v = make() ?: \"fallback\"\n"
                + "var slot: String? = null\n"
                + "var rhs = 0\n"
                + "slot ??= { rhs += 1; \"filled\" }()\n"
                + "slot ??= { rhs += 1; \"ignored\" }()\n"
                + "\"$v:$calls:$slot:$rhs\"\n";
        assertEquals("top:1:filled:1", String.valueOf(compileScriptRun(script)));
        assertEquals("top:1:filled:1", interpRun(script));
    }
}
