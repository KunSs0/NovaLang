package com.novalang.runtime.codegen;

import com.novalang.compiler.analysis.AnalysisResult;
import com.novalang.compiler.analysis.SemanticAnalyzer;
import com.novalang.compiler.analysis.SemanticDiagnostic;
import com.novalang.compiler.ast.decl.Program;
import com.novalang.compiler.lexer.Lexer;
import com.novalang.compiler.parser.Parser;
import com.novalang.ir.NovaIrCompiler;
import com.novalang.runtime.NovaScriptContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 StdlibCryptoCompiled 与 nova.crypto 精确返回类型在编译期拦截误传 String 给 UUID 构造参数，
 * 以及正确传 UUID + 空集合 + null 尾参数时正常编译与执行。
 */
@DisplayName("编译期与运行期: nova.crypto 返回类型与 Java 构造器诊断")
public class CryptoAndConstructorDiagnosticsTest {

    public static final class SampleDeliveryRequest {
        private final UUID id;
        private final String item;
        private final String op;
        private final List<String> records;
        private final Map<String, String> extras;
        private final SampleSnapshot snapshot;

        public SampleDeliveryRequest(
                UUID id,
                String item,
                String op,
                List<String> records,
                Map<String, String> extras,
                SampleSnapshot snapshot
        ) {
            this.id = id;
            this.item = item;
            this.op = op;
            this.records = records;
            this.extras = extras;
            this.snapshot = snapshot;
        }

        public UUID getId() {
            return id;
        }

        public List<String> getRecords() {
            return records;
        }
    }

    public static final class SampleSnapshot {
    }

    private AnalysisResult analyze(String source) {
        Lexer lexer = new Lexer(source, "<crypto-ctor-test>");
        Parser parser = new Parser(lexer, "<crypto-ctor-test>");
        Program program = parser.parse();
        return new SemanticAnalyzer().analyze(program);
    }

    private Object compileAndRun(String code) throws Exception {
        NovaIrCompiler compiler = new NovaIrCompiler();
        compiler.setScriptMode(true);
        Map<String, Class<?>> loaded = compiler.compileAndLoad(code, "crypto_test.nova");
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

    @Test
    @DisplayName("StdlibCryptoCompiled.uuid() 误传给 UUID 构造参数应在编译期拦截")
    void compileTimeRejectsStdlibCryptoUuidPassedToJavaUuidConstructor() {
        String dto = SampleUuidDeliveryDto.class.getName();
        String code = ""
                + "import java " + dto + "\n"
                + "import java com.novalang.runtime.interpreter.stdlib.StdlibCryptoCompiled\n"
                + "fun build() {\n"
                + "    val req = SampleUuidDeliveryDto(\n"
                + "        StdlibCryptoCompiled.uuid(),\n"
                + "        \"item\",\n"
                + "        \"op\",\n"
                + "        emptyList<String>(),\n"
                + "        emptyMap<String, String>(),\n"
                + "        null\n"
                + "    )\n"
                + "}\n";
        AnalysisResult result = analyze(code);
        boolean matched = false;
        for (SemanticDiagnostic d : result.getDiagnostics()) {
            if (d.getSeverity() == SemanticDiagnostic.Severity.ERROR
                    && d.getMessage() != null
                    && d.getMessage().contains("No matching Java constructor found for 'SampleUuidDeliveryDto'")
                    && d.getMessage().contains("String")) {
                matched = true;
                break;
            }
        }
        assertTrue(matched, "应报编译期构造器不匹配且指明 String 实参，实际诊断: " + result.getDiagnostics());
    }

    @Test
    @DisplayName("import nova.crypto.uuid 误传给 UUID 构造参数应在编译期拦截")
    void compileTimeRejectsBuiltinCryptoUuidPassedToJavaUuidConstructor() {
        String dto = SampleUuidDeliveryDto.class.getName();
        String code = ""
                + "import java " + dto + "\n"
                + "import nova.crypto.uuid\n"
                + "fun build() {\n"
                + "    val req = SampleUuidDeliveryDto(\n"
                + "        uuid(),\n"
                + "        \"item\",\n"
                + "        \"op\",\n"
                + "        emptyList<String>(),\n"
                + "        emptyMap<String, String>(),\n"
                + "        null\n"
                + "    )\n"
                + "}\n";
        AnalysisResult result = analyze(code);
        boolean matched = false;
        for (SemanticDiagnostic d : result.getDiagnostics()) {
            if (d.getSeverity() == SemanticDiagnostic.Severity.ERROR
                    && d.getMessage() != null
                    && d.getMessage().contains("No matching Java constructor found for 'SampleUuidDeliveryDto'")
                    && d.getMessage().contains("String")) {
                matched = true;
                break;
            }
        }
        assertTrue(matched, "import nova.crypto.uuid 也应在编译期报错，实际诊断: " + result.getDiagnostics());
    }

    @Test
    @DisplayName("传入真实 UUID + 空集合 + null 尾参数可正常通过编译期并构造实例")
    void constructsDtoWithUuidEmptyCollectionsAndNullTailArg() throws Exception {
        String dto = SampleUuidDeliveryDto.class.getName();
        String code = ""
                + "import java java.util.UUID\n"
                + "import java " + dto + "\n"
                + "val req = SampleUuidDeliveryDto(\n"
                + "    UUID.randomUUID(),\n"
                + "    \"item\",\n"
                + "    \"op\",\n"
                + "    emptyList<String>(),\n"
                + "    emptyMap<String, String>(),\n"
                + "    null\n"
                + ")\n"
                + "req.getRecords().isEmpty()\n";
        AnalysisResult analysis = analyze(code);
        for (SemanticDiagnostic d : analysis.getDiagnostics()) {
            assertFalse(d.getSeverity() == SemanticDiagnostic.Severity.ERROR,
                    "合法构造不应有编译错误: " + analysis.getDiagnostics());
        }
        Object result = compileAndRun(code);
        assertEquals(Boolean.TRUE, result);
    }

    @Test
    @DisplayName("import nova.crypto.* 编译模式调用返回精确 String 与 Long")
    void compiledBuiltinCryptoModuleReturnsTypedValues() throws Exception {
        String code = ""
                + "import nova.crypto.*\n"
                + "val u: String = uuid()\n"
                + "val h: String = md5(\"hello\")\n"
                + "val id: Long = snowflakeId()\n"
                + "val n: String = nanoId(8)\n"
                + "(u.length() == 36) && (h.length() == 32) && (id > 0L) && (n.length() == 8)\n";
        AnalysisResult analysis = analyze(code);
        for (SemanticDiagnostic d : analysis.getDiagnostics()) {
            assertFalse(d.getSeverity() == SemanticDiagnostic.Severity.ERROR,
                    "nova.crypto 精确类型赋值不应有编译错误: " + analysis.getDiagnostics());
        }
        Object result = compileAndRun(code);
        assertEquals(Boolean.TRUE, result);
    }
}
