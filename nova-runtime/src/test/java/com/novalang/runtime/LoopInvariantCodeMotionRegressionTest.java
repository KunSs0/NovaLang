package com.novalang.runtime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("LoopInvariantCodeMotion conditional assignment regression tests")
class LoopInvariantCodeMotionRegressionTest {

    private static final String FOR_LOOP_SCRIPT =
            "class C {\n" +
            "    fun testFor(items: List<Int>): Boolean {\n" +
            "        var ins = false\n" +
            "        for (x in items) {\n" +
            "            if (x > 10) { ins = true }\n" +
            "        }\n" +
            "        return ins\n" +
            "    }\n" +
            "}\n";

    @Test
    @DisplayName("interpreter: for-loop conditional assignment should stay false on empty or unmatched list")
    void interpreterForLoopConditionalAssignment() {
        Object emptyResult = new Nova().eval(FOR_LOOP_SCRIPT + "C().testFor(emptyList<Int>())");
        assertEquals(false, emptyResult);

        Object smallResult = new Nova().eval(FOR_LOOP_SCRIPT + "C().testFor(listOf(1, 2))");
        assertEquals(false, smallResult);

        Object hitResult = new Nova().eval(FOR_LOOP_SCRIPT + "C().testFor(listOf(1, 20))");
        assertEquals(true, hitResult);
    }

    @Test
    @DisplayName("compiled: for-loop conditional assignment should stay false on empty or unmatched list")
    void compiledForLoopConditionalAssignment() {
        Object emptyResult = new Nova()
                .compileToBytecode(FOR_LOOP_SCRIPT + "C().testFor(emptyList<Int>())", "licm-for-empty.nova")
                .run();
        assertEquals(false, emptyResult);

        Object smallResult = new Nova()
                .compileToBytecode(FOR_LOOP_SCRIPT + "C().testFor(listOf(1, 2))", "licm-for-small.nova")
                .run();
        assertEquals(false, smallResult);

        Object hitResult = new Nova()
                .compileToBytecode(FOR_LOOP_SCRIPT + "C().testFor(listOf(1, 20))", "licm-for-hit.nova")
                .run();
        assertEquals(true, hitResult);
    }

    @Test
    @DisplayName("interpreter & compiled: while-loop conditional assignment should stay false when body never executes")
    void whileLoopZeroIterationConditionalAssignment() {
        String script =
                "fun check(n: Int): Boolean {\n" +
                "    var hasUnknown = false\n" +
                "    var i = 0\n" +
                "    while (i < n) {\n" +
                "        if (i == 99) { hasUnknown = true }\n" +
                "        i = i + 1\n" +
                "    }\n" +
                "    return hasUnknown\n" +
                "}\n" +
                "check(0)";

        assertEquals(false, new Nova().eval(script));
        assertEquals(false, new Nova().compileToBytecode(script, "licm-while-zero.nova").run());
    }
}
