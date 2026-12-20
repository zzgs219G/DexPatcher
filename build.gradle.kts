// DexPatcher：dex 字节级增量编辑核心（DexPatcher / PoolInjector / FastInjector 等）。
//
// ── 它是什么 ──
// 「只改必须改的字节」的 dex 写入器：原文件原样拷贝 → 末尾追加新的
// code_item / class_data_item（或重建索引段）→ 原位改几个 4 字节指针 →
// 重写 map_list → 重算 checksum/signature。
// 实测对比（jian_box 侧记录）：
//   · DexPool.writeTo 重建整个池，40MB/16972 类的 dex 什么都不改也要 11.5 s
//   · 本模块的增量路径「往一个方法开头插 1 条指令」只需要动十几个字节，80 ms
//
// ── 为什么是 java-library 而不是 android-library ──
// 无任何 `import android.*`（实测 0），依赖只有 java.* / kotlin stdlib /
// com.android.tools.smali:smali-dexlib2。用 Android 插件会拖慢编译、
// 且让测试必须跑在 Android 单测框架里。
//
// ── 包名 ──
// `dexpatcher`（平铺，不嵌 com.xixin.* —— 独立依赖库不该继承 jian_box 的
// apkforge-core 嵌套包路径）。搬到本仓库时已从
// `com.xixin.apkforge.core.dex[.patch]` 收敛为单层 `dexpatcher`。
// ⚠️ jian_box 侧仍在用旧包名（那 22 个文件还留在 apkforge-core 里）；
// 让 jian_box 改用本库时要同步改它的 import。
//
// ── 为什么需要 smali-dexlib2 ──
// 只用于**读**（PoolInjector 读原 dex 指令引用、InstructionRefRemapper 拿
// 指令偏移）。写字节的路径（DexPatcher / ClassDataItem / Leb128 / ByteSink）
// 完全自研，不用 dexlib2。
// 用 com.android.tools.smali（Google 接手）而非 org.smali（2020 年停更）。

plugins {
    `java-library`
    kotlin("jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

sourceSets {
    main {
        java.setSrcDirs(listOf("src/main/kotlin"))
    }
    test {
        java.setSrcDirs(listOf("src/test/kotlin"))
    }
}

dependencies {
    api("com.android.tools.smali:smali-dexlib2:3.0.10")
    testImplementation("junit:junit:4.13.2")
}
