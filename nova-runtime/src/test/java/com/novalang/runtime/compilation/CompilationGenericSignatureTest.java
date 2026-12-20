package com.novalang.runtime.compilation;

import com.novalang.runtime.CompiledNova;
import com.novalang.runtime.Nova;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证跨编译组的泛型属性与函数签名（尤其是 {@code Map<String, V>.get}）完整保留泛型类型实参，
 * 避免退化为 {@code Any?} 导致初始化可空变量或再次赋值报类型不兼容。
 */
@DisplayName("跨编译组泛型签名保留回归测试 (NL-05)")
class CompilationGenericSignatureTest {

    @TempDir
    Path root;

    @Test
    @DisplayName("跨模块 Map<String, V>.get 保留值类型，可直接初始化可空变量并再次赋值")
    void crossGroupMapGetPreservesValueTypeForInitAndReassignment() throws Exception {
        CompilationTestSupport.write(root, "rules.nova",
                "class WarehouseVaultConfig(val id: String, val title: String)\n"
                        + "class WarehouseGroupConfig(val id: String, val rowExpandCosts: Map<Int, Int>, val vaults: List<WarehouseVaultConfig>)\n"
                        + "class WarehouseConfig(val defaultGroup: String, val groups: Map<String, WarehouseGroupConfig>)\n"
                        + "object WarehouseRules {\n"
                        + "    fun defaultConfig(): WarehouseConfig {\n"
                        + "        val vault = WarehouseVaultConfig(\"main\", \"主仓\")\n"
                        + "        val group = WarehouseGroupConfig(\"haidelier\", mapOf(1 to 100), listOf(vault))\n"
                        + "        return WarehouseConfig(\"haidelier\", mapOf(\"haidelier\" to group))\n"
                        + "    }\n"
                        + "}\n");

        Path entry = CompilationTestSupport.write(root, "main.nova",
                "import \"./rules\"\n"
                        + "object WarehouseServer {\n"
                        + "    var warehouseConfig: WarehouseConfig = WarehouseRules.defaultConfig()\n"
                        + "    fun resolveSummary(viewingGroupId: String): String {\n"
                        + "        val activeGroup: WarehouseGroupConfig? = warehouseConfig.groups.get(viewingGroupId)\n"
                        + "        var group: WarehouseGroupConfig? = activeGroup\n"
                        + "        if (group == null) {\n"
                        + "            group = warehouseConfig.groups.get(warehouseConfig.defaultGroup)\n"
                        + "        }\n"
                        + "        if (group == null) {\n"
                        + "            return \"none\"\n"
                        + "        }\n"
                        + "        val cost: Int? = group.rowExpandCosts.get(1)\n"
                        + "        val firstVault: WarehouseVaultConfig? = group.vaults.firstOrNull()\n"
                        + "        return group.id + \":\" + (cost ?: -1) + \":\" + (firstVault?.title ?: \"\")\n"
                        + "    }\n"
                        + "}\n"
                        + "fun runMissing(): String { return WarehouseServer.resolveSummary(\"missing\") }\n"
                        + "fun runHit(): String { return WarehouseServer.resolveSummary(\"haidelier\") }\n");

        try (CompiledNova program = new Nova().compileToBytecode(entry)) {
            program.run();
            assertEquals("haidelier:100:主仓", program.call("runHit"));
            assertEquals("haidelier:100:主仓", program.call("runMissing"));
        }
    }

    @Test
    @DisplayName("跨模块 Map<String, V>.get 仍维持静态类型安全，拒绝赋值给不兼容类型")
    void crossGroupMapGetRejectsIncompatibleAssignment() throws Exception {
        CompilationTestSupport.write(root, "rules.nova",
                "class GroupInfo(val id: String)\n"
                        + "class ConfigHolder(val groups: Map<String, GroupInfo>)\n");

        Path entry = CompilationTestSupport.write(root, "bad.nova",
                "import \"./rules\"\n"
                        + "fun broken(holder: ConfigHolder): Int? {\n"
                        + "    val wrong: Int? = holder.groups.get(\"a\")\n"
                        + "    return wrong\n"
                        + "}\n");

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> new Nova().compileToBytecode(entry));
        assertTrue(failure.getMessage() != null && !failure.getMessage().isEmpty(),
                "将 Map<String, GroupInfo>.get 赋给 Int? 必须在编译期报错");
    }

    @Test
    @DisplayName("跨模块嵌套泛型、可空类型实参、Map<String, Any?>、星投影与顶层泛型字段均正确保留")
    void crossGroupNestedNullableWildcardAndTopLevelGenericSignatures() throws Exception {
        CompilationTestSupport.write(root, "api.nova",
                "class Entry(val name: String)\n"
                        + "class Snapshot(val raw: Map<*, *>, val entries: Map<String, List<Entry?>>)\n"
                        + "val globalEntries: Map<String, Entry> = mapOf(\"k1\" to Entry(\"global\"))\n"
                        + "object Api {\n"
                        + "    fun buildMetadata(extra: Map<String, Any?>): Map<String, Any?> {\n"
                        + "        return extra\n"
                        + "    }\n"
                        + "    fun lookupEntries(table: Map<String, List<Entry?>>, key: String): List<Entry?>? {\n"
                        + "        return table.get(key)\n"
                        + "    }\n"
                        + "    fun createSnapshot(): Snapshot {\n"
                        + "        val e: Entry? = Entry(\"nested\")\n"
                        + "        return Snapshot(mapOf(\"ok\" to 1), mapOf(\"g\" to listOf(e, null)))\n"
                        + "    }\n"
                        + "}\n");

        Path entry = CompilationTestSupport.write(root, "consumer.nova",
                "import \"./api\"\n"
                        + "fun verify(): String {\n"
                        + "    val snap: Snapshot = Api.createSnapshot()\n"
                        + "    val list: List<Entry?>? = Api.lookupEntries(snap.entries, \"g\")\n"
                        + "    val first: Entry? = list?.firstOrNull()\n"
                        + "    val meta: Map<String, Any?> = Api.buildMetadata(mapOf<String, Any?>(\"a\" to 1, \"b\" to null))\n"
                        + "    val globalItem: Entry? = globalEntries.get(\"k1\")\n"
                        + "    val nullableMap: Map<String, Entry>? = globalEntries\n"
                        + "    val safeItem: Entry? = nullableMap?.get(\"k1\")\n"
                        + "    return (first?.name ?: \"\") + \"|\" + (globalItem?.name ?: \"\") + \"|\" + (safeItem?.name ?: \"\") + \"|\" + meta.size() + \"|\" + snap.raw.size()\n"
                        + "}\n");

        try (CompiledNova program = new Nova().compileToBytecode(entry)) {
            program.run();
            assertEquals("nested|global|global|2|1", program.call("verify"));
        }
    }

    @Test
    @DisplayName("跨编译组 Object 返回签名保持动态语义，可继续传入具体类型参数")
    void crossGroupRawObjectReturnKeepsDynamicCompatibility() throws Exception {
        CompilationTestSupport.write(root, "api.nova",
                "object LegacyPayloadBridge {\n"
                        + "    fun payload(): Any {\n"
                        + "        return \"payload\"\n"
                        + "    }\n"
                        + "}\n");

        Path entry = CompilationTestSupport.write(root, "consumer.nova",
                "import \"./api\"\n"
                        + "fun readLength(text: String): Int {\n"
                        + "    return text.length\n"
                        + "}\n"
                        + "fun consume(): Int {\n"
                        + "    return readLength(LegacyPayloadBridge.payload())\n"
                        + "}\n");

        try (CompiledNova program = new Nova().compileToBytecode(entry)) {
            program.run();
            assertEquals(7, program.call("consume"));
        }
    }
}
