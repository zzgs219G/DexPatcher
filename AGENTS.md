# AGENTS.md — DexPatcher 的 AI 协作契约

> 给要改这个仓库的 AI（以及人类）。**动手前读完 §0（不到 60 行）**。
> 违反其中任何一条，改动视为无效，必须回滚。
>
> 本文件的章节号（`§0` / `§1` …）可能被文档引用；重排内容可以，
> 改编号要 `grep -rn "AGENTS" .` 把引用一并改掉。

---

## 0. 八条铁律（看完就能干活）

| # | 铁律 | 违反的代价 |
|---|---|---|
| 1 | **改完必须跑测试 + 反向验证**（§1）。改坏生产代码而测试还绿 = 假防线 | 假绿测试曾掩盖"0 条有效断言" |
| 2 | **`skip` 的测试 = 没有这个测试**（§1.2）。`./gradlew test` 的 `OK` 里有 13 条是 `assume` 跳过 | `BUILD SUCCESSFUL` 时实际只跑了 16 条 |
| 3 | **ART 四条布局约束不可违反**（§2）。map 递增 / 物理顺序 / 零填充 / 同 type 连续 | 产物结构合法、dexlib2 能读，**只有真机跑才炸** |
| 4 | **不许绕过 `@Deprecated` 的 `DexPatcher.replaceCode`**（§2.2）。它产出 ART 拒收的 dex | 已知缺陷的公开入口还在那 |
| 5 | **改完 `version.env` 的版本号，就不许覆写已发布的同版本**（§4） | 版本是不可变契约，覆盖会让下游不知情拿到不同内容 |
| 6 | **发布只走 `CNB_PUBLISH=1` 或云端流水线**（§4）。不许本地手推制品库 | 同 #5 |
| 7 | **没验证的事就写"未实测"**（§5）。别把估算写得像结论 | 「L2 快 5–10 倍」曾标在文档里没测过 |
| 8 | **包名是 `dexpatcher` 单层**（§3）。别再嵌回 `com.xixin.*` | 独立库不该继承消费方的包路径 |

---

## 1. 验证：怎么证明改动是对的

### 1.1 本机编译（手机/无 gradle）

本机**不要跑 gradle**（会拉起 daemon + 编译器，内存压力杀后台）。用 kotlinc：

```bash
KC=$(find ~/.gradle/caches -name "kotlin-compiler-embeddable-2.5.0.jar"|head -1)
STD=$(find ~/.gradle/caches -name "kotlin-stdlib-2.5.0.jar"|head -1)
REF=$(find ~/.gradle/caches -name "kotlin-reflect-2.3.20.jar"|head -1)
COR=$(find ~/.gradle/caches -name "kotlinx-coroutines-core-jvm-1.8.0.jar"|head -1)
ANN=$(find ~/.gradle/caches -name "annotations-23.0.0.jar"|head -1)
DEXLIB=$(find ~/.gradle/caches -name "smali-dexlib2-3.0.10.jar"|head -1)
JUNIT=$(find ~/.gradle/caches -name "junit-4.13.2.jar"|head -1)
HAM=$(find ~/.gradle/caches -name "hamcrest-core-1.3.jar"|head -1)

# main
java -cp "$KC:$STD:$REF:$COR:$ANN" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -cp "$STD:$DEXLIB" -d build/classes -jvm-target 17 \
  $(find src/main/kotlin -name "*.kt")

# test（⚠️ 必须带 -Xfriend-paths，否则 internal 不可见）
java -cp "$KC:$STD:$REF:$COR:$ANN" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -Xfriend-paths=build/classes \
  -cp "$STD:$DEXLIB:$JUNIT:$HAM:build/classes" -d build/test-classes -jvm-target 17 \
  $(find src/test/kotlin -name "*.kt")

# 跑（⚠️ 用 RunListener 数 skip，别信 OK (N tests)）
java -cp "build/classes:build/test-classes:$STD:$DEXLIB:$JUNIT:$HAM" \
  org.junit.runner.JUnitCore <类名...>
```

> ⚠️ `java -cp` 里 kotlinc 缺 `annotations` 会抛 `NoClassDefFoundError: org/jetbrains/annotations/NotNull`；
> 缺 `kotlin-reflect` 会抛 `NoSuchMethod`。上面 4 个 `$KC:$STD:$REF:$COR:$ANN` 缺一不可。
> `jansi` 的 `UnsatisfiedLinkError` 噪音可忽略（不影响编译）。

### 1.2 别被 `OK (N tests)` 骗（**实测踩过**）

```bash
java ... org.junit.runner.JUnitCore <类...>    # 打印 OK (29 tests)
```
这**不代表** 29 条都跑了：`assumeTrue` 的失败在 JUnitCore 里仍是 `OK`。

**判据**：写一个 `RunListener` 数 `testAssumptionFailure`：

```java
public void testAssumptionFailure(Failure f) { skipped++; }
```
`started=29 skipped=13 failed=0` —— 这才是真相（13 条依赖 `~/i.apk` 等外部样本，
样本不在 → 跳过）。**新增的测试不许再依赖外部样本**（用 `SynthDex.host()` 合成）。

### 1.3 反向验证（必做）

改完一处，**故意把它改回错的**，确认测试变红，再还原。

> 实例：把 `InstructionEncoder` 的 3rc 字序改回 `[u0, start, methodIdx]`
> → `InjectionRegressionTest` 里两条 3rc 用例立刻 `FAIL`；还原后回到 `failed=0`。
> 不做这一步，不知道这些测试是不是摆设。

### 1.4 CI 侧

云端流水线在 `.cnb.yml`（PR 自动回归 / 手动构建 / 手动发布）。
**本机没法验证 `.cnb.yml` 的语法**（只能等云端跑）。改它要小心，
语法错误只在云端暴露。

---

## 2. ART 的硬约束（写入层的设计地基）

dex 文件被 ART 校验，违反以下任一条**产物能被 dexlib2 读、结构检查也过，但真机拒收**
（`dex_file_verifier.cc`）：

1. **map 项 offset 严格递增**（`CheckMap`）
2. **物理布局必须与 map 顺序一致**（`CheckIntraSection`）
3. **段间只能全零填充**（`CheckPadding`）
4. **同一 type 的 item 必须连续**（map 只记「起点 + 个数」）

附加（`PoolInjector` 注释里逐条踩过）：

- 各 id 表必须按规范排序（string 按 UTF-16 码元、type 按 descriptor_idx、
  proto 按 return+params、field/method 按 class/name/…、class_def 按 class_idx
  **且父类/接口先于实现**）
- 各段对齐不同：`string_data` / `class_data` / `debug_info` / `annotation_item` /
  `encoded_array` 是 1 字节对齐，其余 4 字节
- 「段内偏移 0」有歧义 → 代码里统一用「**偏移 + 1**」哨兵
- `map_list` 必须是**文件最后一项**；`file_size` 取 map 写完后的真实结束位置

### 2.1 两条写入路径（别搞混）

| 路径 | 入口 | 干嘛 |
|---|---|---|
| 实际生效 | `FastInjector.tryInject` → `PoolInjector.addMethodRefs` | 池注入 + 指令注入（**全段重排**） |
| 已废弃 | `DexPatcher.replaceCode` | 原位追加，**违反 ART 约束**，`@Deprecated` |

**`FastInjector` 的注释曾写「能增量 → DexPatcher.replaceCode」是错的**（代码走 `PoolInjector`）。
改注释前先 grep 实际调用。

### 2.2 已知的陷阱（都是踩过的，别再犯）

| 陷阱 | 说明 |
|---|---|
| 3rc 字序 | `[u0, method_idx, start_reg]` —— method_idx 在**字 1**，与 35c 同位置。别按「寄存器在前」的直觉写反 |
| `code_off` 是绝对值 | `class_data_item` 里 `method_idx_diff` 是差分，但 `code_off` 是**绝对值**，不能累加 |
| `outs_size` | 插 invoke 后必须 `max(原值, 新需求的实参寄存器数)`，否则 ART 报 `outs_size too small` |
| `debug_info` | 头部插了 N 条指令，debug_info 里所有 addr（指令序号）要 +N，否则行号整体偏 N |
| `debug_info_off` | `CodeItemBuilder.build(...)` 必须把原 `debug_info_off` 传下去，默认 0 会丢行号 |
| 多条 calls | 每条 invoke 的 `method_idx` 回填位置**各自不同**（由 `InstructionEncoder` 报），不能共用一个下标 |
| `map_list` 计数 | 追加了 code_item / class_data_item，count 要 +1，且漏建项（原 map 无 code_item）也要补 |

---

## 3. 代码结构约束

- **单层包 `dexpatcher`**（不嵌 `com.xixin.*`）。22 个 main 文件平铺。
- **无 `import android.*`**（0 处）。这是 `java-library` 而非 `android-library` 的前提。
- 依赖只有 `com.android.tools.smali:smali-dexlib2:3.0.10`（**只用于读**）+ kotlin-stdlib。
  **写字节的路径完全自研**，不要引 dexlib2 的 `DexPool.writeTo`（慢 11.5 s/40MB）。
- `DexFormat.kt` 是**唯一允许出现魔数**的地方（偏移、常量）。
- 测试不许依赖外部样本文件（`~/i.apk` 等）—— 用 `SynthDex.host()` 合成。

---

## 4. 发布纪律

- 版本号/坐标的**单一数据源** = `local-build/version.env`（Gradle 与 ci.sh 都读它）。
- **已发布版本不可覆写**（版本号是不可变契约）。改版本 → 发新版本号。
- `0.1.0` 已发布且**含缺陷**（多条 calls / 3rc / outs_size），
  `version.env` 里已写明「不要再用」；修复在 `0.1.1`。
- 发布只走：`CNB_PUBLISH=1 bash local-build/ci.sh publish`（或云端按钮）。
  令牌 `CNB_TOKEN`（云端注入）或 `gradle.properties` 的 `cnbArtifactsGradlePassword`。
- 坐标：`com.zzgs219:dexpatcher:<version>` @ `maven.cnb.cool/zzgs219/maven-libs`。
- **别改 `.cnb.yml`** 除非必要，本机验证不了。

---

## 5. 文档规矩

- `docs/架构文档.md`：架构 + 缺陷审核 + 分级设计方案（L0–L4）。
- `docs/流程文档.md`：项目树、构建/测试/发布流程。
- `docs/发布流程.md`：发布每一步。
- **数字标注来源**：实测的写"实测 + 命令"，估算的写"未实测"。
  「L2 快 5–10 倍」在文档里标的是**未实测**，别改成确定值。
- 改完代码同步改文档（尤其"能力边界"表）。

---

## 6. 未完成的（2026-12-20 状态）

| 项 | 状态 |
|---|---|
| L0/L1/L2 分级增量（架构文档 §3.3） | ❌ 只设计，没实现；现在跑的是 `PoolInjector` 全段重排 |
| L2 的收益数字 | ❌ 未实测 |
| `docs/` 外的大文档 | ✅ 已归入 `docs/`（本文件 + 三份） |
| jian_box 切依赖 | ❌ `apkforge-core` 里 22 个原文件还在（重复两份） |
| `./gradlew test` 的 13 条 skip | ❌ 老测试仍依赖外部样本（新增的已合成） |
