# DexPatcher

dex 字节级的**增量编辑器**：只改必须改的字节，其余原样拷贝。

从 `jian_box` 的 `apkforge-core` 搬出（2026-12-20），目标是三处共用一套：
jian_box、Dex2C、artifact-pipeline。

## 为什么需要它

`DexPool.writeTo`（dexlib2 的全量写回）会重建整个字符串池／类型池／方法池：

| 操作 | 耗时 | 说明 |
|---|---|---|
| `DexPool.writeTo`（什么都不改） | 8.9 ~ 11.5 s | 40MB、16972 类的 dex（实测） |
| `PoolInjector.addMethodRef`（池注入 + 插 1 条 invoke） | 1.8 s 量级 | 重建全部数据段（**不是**「只动十几个字节」） |

所以「**读**用 dexlib2，**写**自己来」——dexlib2 保持官方版本，不 fork。

> ⚠️ 早先这里写的是「增量写只需 80 ms / 只动十几个字节」——那是 `DexPatcher.replaceCode`
> 的旧说法，它产出的是 ART 拒收的 dex（见下），**不能作为本库的性能承诺**。
> 现在的实际路径是 `PoolInjector`（全段重排，比 `DexPool` 快 3~5 倍，不是 100 倍）。
> 真正的「快路径」（L0/L1/L2）还在设计阶段，收益数字**未实测**，见架构文档 §3。

## 增量写入怎么做的

> ⚠️ 下面这段描述的是 `DexPatcher.replaceCode` 的**旧做法**，它违反 ART 的布局约束
> （同 type 必须连续 / map offset 递增 / 段间零填充），产物会被 ART 拒收，
> 仓库内已无调用。**当前实际生效的写入路径是 `PoolInjector`**（池注入 + 全段重排）。
> 审核结论与「增量写入的完整设计方案（L0–L4 分级）」见
> [架构文档.md](docs/架构文档.md) 第二、三章。

```
1. 原文件 0 .. 原大小   → 原样拷贝（一个字节不动）
2. 文件末尾追加         → 新 code_item
3. 文件末尾继续追加     → 新 class_data_item
4. 原位改 4 字节        → class_def_item.class_data_off
5. 原位改 header        → file_size / data_size
6. 重写 map_list 到文件末尾（dex 规范要求它必须是最后一个结构）
7. 重算                 → Adler32 checksum + SHA-1 signature
旧 code_item / class_data_item 留在原地成为孤儿 —— 这是「不移动任何既有
数据」的代价：文件略大，换零拷贝成本。
```

## 能力边界（三条，不是妥协而是「增量」的固有前提）

- **不支持带 try/catch 的方法**（`tries_size > 0`）—— 要重算 try 项偏移并
  满足 4 字节对齐。遇到时如实报错，调用方走全量路径。
- **不支持新增方法**（`class_data_item` 里没有这个条目）—— 那是「修改结构」
  而不是「替换方法体」，需同步 `method_ids`。
- **不支持修改指令引用的常量池** —— 注入的调用指向的类／方法必须已在池里。
  要改池走 `PoolInjector`（重建索引段，数据段不动）。

## 模块结构

全部单层包 `dexpatcher`：

| 文件 | 职责 |
|---|---|
| `DexPatcher.kt` | 增量写入入口：`replaceCode(dexBytes, req)` |
| `FastInjector.kt` | 门面：先试增量，不行如实说为什么 → 调用方退回全量 |
| `PoolInjector.kt` | 池注入（重建索引段，追加到文件末尾） |
| `DexCallInjector.kt` | 全量路径（dexlib2 `DexPool`） |
| `ClassDataItem.kt` | `class_data_item` 解析／重编码（差分编码！） |
| `CodeItemBuilder.kt` | `code_item` 构造 |
| `InstructionEncoder.kt` | smali invoke → 35c／3rc 指令字 |
| `DexFormat.kt` `DexBuffer.kt` `Leb128.kt` `ByteSink.kt` | 底层原语 |
| `InstructionRefRemapper.kt` `ClassDataRemapper.kt` `DebugInfoRemapper.kt` `AnnotationRemapper.kt` `EncodedValueRemapper.kt` `TryBlockRemapper.kt` `TypeListRemapper.kt` | 索引重映射 |
| `DexSectionLayout.kt` | 段布局 |
| `Mutf8Codec.kt` | MUTF-8 编解码 |
| `DexOpcodes.kt` `SmaliCallParser.kt` | dex 版本／smali invoke 解析 |

依赖：仅 `com.android.tools.smali:smali-dexlib2:3.0.10`（**只用于读**）
+ kotlin-stdlib。无任何 `import android.*`。

## 发布（组织级制品库）

| 项 | 值 |
|---|---|
| 坐标 | `com.zzgs219:dexpatcher:<VERSION>` |
| 制品库 | `zzgs219/maven-libs`（公开，匿名可读） |
| 地址 | `https://maven.cnb.cool/zzgs219/maven-libs/-/packages/` |

```kotlin
// settings.gradle.kts
maven { url = uri("https://maven.cnb.cool/zzgs219/maven-libs/-/packages/") }
// build.gradle.kts
implementation("com.zzgs219:dexpatcher:<VERSION>")
```

改版本号只改 `local-build/version.env` 一处；发布走 `.cnb.yml` 的
`web_trigger_publish` 按钮或 `CNB_PUBLISH=1 bash local-build/ci.sh publish`。
完整步骤见 [docs/发布流程.md](docs/发布流程.md)。

## 文档

| 文档 | 内容 |
|---|---|
| [AGENTS.md](AGENTS.md) | **给 AI/维护者的铁律**（改代码前先读）：验证、ART 约束、发布纪律 |
| [流程文档.md](docs/流程文档.md) | 项目树状结构、构建/测试/发布流程、改动记录 |
| [架构文档.md](docs/架构文档.md) | 分层架构 + **现有增量写法审核（P0/P1 缺陷清单）** + 完整设计方案（L0–L4 分级） |
| [docs/发布流程.md](docs/发布流程.md) | 制品坐标、发布入口、发布后验证、下游接入、常见问题 |

## 测试

```bash
# 手机上不能跑 gradle（会拉起 daemon 杀后台），用 kotlinc 手动：见下方「本机构建」
# 标题下四行命令
```

10 个测试类（29 条用例）：

- **`InjectionRegressionTest`（15 条，全部跑真断言）** —— 用 `SynthDex` 现场编的
  合成 dex，不依赖外部样本。覆盖：多条 calls 各自的 method_idx、3rc 的字序、
  `outs_size` 重算、`debug_info` 保留 + addr 平移、不写磁盘诊断文件、
  幂等性、不适用分支。
- 其余 9 个旧类（14 条）仍依赖外部样本 APK（`~/i.apk`、`~/o.apk`、`~/orig.apk` 等），
  样本不在仓库里时用 `assumeTrue` 跳过。

`./gradlew test` 实测：`tests=29 skipped=13 failures=0` —— 跳过的是那 9 个旧类里
缺样本的 13 条，新加的 15 条全跑。详见 [架构文档.md](docs/架构文档.md) §2.4。

⚠️ 另有 6 个测试仍留在 jian_box（依赖 `apk.ApkRepackager` / `axml.AxmlManifest` /
`apk.ApkInjectPipeline`，这些没搬过来）。

## 已知限制（用之前先看）

以下能力边界是**当前版本就是这样**，不是待修的 bug：

| 场景 | 现状 |
|---|---|
| 目标方法带 try/catch | ❌ 增量路径不支持 → 返回 `NotApplicable`，调用方走全量 |
| 目标方法不存在（要新建） | ❌ 同上 |
| `replaceBody`（整段替换） | ❌ 同上 |
| 接收 invoke 返回值（`move-result-*`） | ❌ 不支持（要扩 `registers_size`） |
| 注入寄存器引用 `v` 族（局部寄存器） | ⚠️ 允许但只报 warning；方法开头它可能未赋值 |
| 注入多条 calls | ✅ 支持（每条各自登记 method_idx） |
| 寄存器 >v15 或 >5 个 | ✅ 自动升 3rc（/range）形态 |
| debug_info 行号 | ✅ 保留，并把 addr 按插入指令数平移 |

调用的推荐姿势：
```kotlin
val r = FastInjector.tryInject(dex, spec)
when (r) {
    is FastInjector.Result.Injected -> r.dex          // 成功
    is FastInjector.Result.NotApplicable -> DexCallInjector.inject(dex, spec)  // 退回全量
}
```

`DexPatcher.replaceCode` **已 `@Deprecated`**（它违反 ART 四条布局约束、产物被拒收），
不要再用。

## 已知未完成

- **jian_box 侧还没切依赖**：`apkforge-core` 里那 22 个原文件还在（重复两份）。
- 旧包名 `com.xixin.apkforge.core.dex[.patch]` → `dexpatcher`：本仓已改，
  jian_box 侧 21 个文件 37 处 import 待同步。
- 真正的「只改必须改的字节」的增量路径（L0/L1/L2）**只有设计稿**
  （架构文档 §3），没实现；现在跑的是 `PoolInjector` 的全段重排。
