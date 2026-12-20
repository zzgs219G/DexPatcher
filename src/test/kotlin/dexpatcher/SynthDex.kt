package dexpatcher

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.debug.DebugItem
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.debug.ImmutableLineNumber
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool

/**
 * 合成 dex 的测试夹具。
 *
 * 【为什么需要它】原来的 14 条用例全部依赖 `~/i.apk` 之类的外部样本，
 * 样本不在仓库里时用 `assumeTrue` 跳过 —— `./gradlew test` 显示
 * `BUILD SUCCESSFUL` 但**一条断言都没跑**（实测 started=14 skipped=13）。
 *
 * 这里用 dexlib2 的 `DexPool` 现场编一个几百字节的 dex：
 * 一个类 `Lt/Host;` + 一个小方法。不依赖任何外部文件，
 * 所有与「多条 call / 3rc / outs_size / debug_info」相关的回归测试都能真跑。
 */
internal object SynthDex {

    /** 一条指令的构造辅助：`invoke-static {}` 调宿主自己的方法。 */
    private fun invokeStatic(owner: String, name: String): Instruction = ImmutableInstruction35c(
        Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0,
        ImmutableMethodReference(owner, name, emptyList(), "V"),
    )

    fun method(
        owner: String,
        name: String,
        params: List<String> = emptyList(),
        ret: String = "V",
        registers: Int = 1,
        insns: List<Instruction> = listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
        debug: List<DebugItem>? = null,
        accessFlags: Int = 0x1,
    ): ImmutableMethod = ImmutableMethod(
        owner, name,
        params.map { ImmutableMethodParameter(it, null, null) },
        ret, accessFlags, null, null,
        ImmutableMethodImplementation(registers, insns, null, debug),
    )

    /**
     * 最小宿主 dex：`Lt/Host;` 里放
     *  - `helper()V` —— 一个空方法（让指令里有个真实的 method_idx 作对照）
     *  - `run()V`    —— 注入目标，registers=4，带两行行号信息（测 debug_info 保留）
     *
     * 用 4 个方法寄存器而非 1 个，是为了 `p0` 落在 v3（<=15），走 35c 形态。
     */
    fun host(registers: Int = 4, debug: Boolean = true): ByteArray = build(
        listOf(
            method("Lt/Host;", "helper"),
            method(
                "Lt/Host;", "run", registers = registers,
                insns = listOf(
                    invokeStatic("Lt/Host;", "helper"),
                    ImmutableInstruction10x(Opcode.RETURN_VOID),
                ),
                debug = if (debug) {
                    listOf(ImmutableLineNumber(0, 42), ImmutableLineNumber(1, 43))
                } else null,
            ),
        )
    )

    /**
     * 带**两个 `return-void`** 的方法（无 debug_info）—— 测 `insertBeforeReturn`：
     * 「每个 return 前都插」而不是只插最后一个。
     *
     * `run` 里：`if-eqz p0, :ret1` → `return-void`  → `:ret1` → `return-void`
     * （用 10t = goto/16 的 if-eqz 不好构造，直接用两条 return-void 相邻 —— 
     *  目的只是让指令流里出现 **2 个** return-void。）
     */
    fun hostTwoReturns(registers: Int = 4): ByteArray = build(
        listOf(
            method("Lt/Host;", "helper"),
            method(
                "Lt/Host;", "run", registers = registers,
                insns = listOf(
                    ImmutableInstruction10x(Opcode.NOP),   // 占位（让第 1 条不是 return）
                    ImmutableInstruction10x(Opcode.RETURN_VOID),
                    ImmutableInstruction10x(Opcode.NOP),
                    ImmutableInstruction10x(Opcode.RETURN_VOID),
                ),
                debug = null,
            ),
        )
    )

    /** 只含 `helper()` 的极简 dex（没有可注入的目标方法，测「方法不存在」的分支）。 */
    fun hostOnlyHelper(): ByteArray = build(listOf(method("Lt/Host;", "helper")))

    private fun build(methods: List<ImmutableMethod>): ByteArray {
        val cls = ImmutableClassDef(
            "Lt/Host;", 0x1, "Ljava/lang/Object;", null, null, null, null, methods,
        )
        val store = MemoryDataStore(64 * 1024)
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.forApi(21), listOf(cls)))
        return store.data
    }

    /** 解析产物 dex（dexlib2 能读 = 结构自洽的第一道检查）。 */
    fun parse(dex: ByteArray): com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile =
        com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
            .fromInputStream(DexOpcodes.forBytes(dex), dex.inputStream())

    /** 取某方法的 code_item 偏移（首条指令的 instructionStart - 16）。 */
    fun codeOff(dex: ByteArray, cls: String, name: String): Int {
        val c = parse(dex).classes.first { it.type == cls }
        val m = c.methods.first { it.name == name }
        val first = m.implementation!!.instructions.first()
            as com.android.tools.smali.dexlib2.dexbacked.instruction.DexBackedInstruction
        return first.instructionStart - DexFormat.CODE_ITEM_HEADER
    }

    /** 取某方法 code_item 头里的 outs_size。 */
    fun outsSize(dex: ByteArray, cls: String, name: String): Int {
        val co = codeOff(dex, cls, name)
        return DexBuffer(dex).u16(co + DexFormat.CI_OUTS_SIZE)
    }

    /** 取某方法 code_item 头里的 debug_info_off。 */
    fun debugInfoOff(dex: ByteArray, cls: String, name: String): Int {
        val co = codeOff(dex, cls, name)
        return DexBuffer(dex).u32AsInt(co + DexFormat.CI_DEBUG_INFO_OFF, "dbg")
    }

    /** 产物里某方法的指令列表（供断言「invoke 指向谁」）。 */
    fun insns(dex: ByteArray, cls: String, name: String): List<Instruction> {
        val c = parse(dex).classes.first { it.type == cls }
        return c.methods.first { it.name == name }.implementation!!.instructions.toList()
    }

    /** 指令里的方法引用全名（`Lt/Ext;->a()V` 形态）；非引用指令返回 null。 */
    fun refName(insn: Instruction): String? {
        val ref = (insn as? com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction)
            ?.reference as? com.android.tools.smali.dexlib2.iface.reference.MethodReference
            ?: return null
        return ref.definingClass + "->" + ref.name +
            "(" + ref.parameterTypes.joinToString("") + ")" + ref.returnType
    }
}
