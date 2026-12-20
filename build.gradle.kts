import java.util.Properties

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
    kotlin("jvm") version "2.5.0"
    `maven-publish`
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

// ── 版本号与坐标：读 local-build/version.env（单一数据源）──
// 与 xCrash 同样做法：bash 脚本也读这个文件，避免版本号散落两处。
val releaseProps: Properties = run {
    val f = rootProject.file("local-build/version.env")
    require(f.isFile) { "缺少 local-build/version.env" }
    val p = Properties()
    f.inputStream().use { stream -> p.load(stream) }
    p
}
group = releaseProps.getProperty("GROUP_ID")
version = releaseProps.getProperty("VERSION")

// ── 发布到 CNB 组织级 Maven 制品库 ──
//
// 制品库是公开的（匿名可读），但**写入**要令牌：CNB_TOKEN（云端由平台注入）
// 或本地 gradle.properties 里的 cnbArtifactsGradlePassword。
// 拿不到令牌时不在这里报错 —— 平时 `./gradlew build/test` 不该被发布配置拖累，
// 只有真跑 publish 任务才会 401。
tasks.register<Jar>("sourcesJar") {
    archiveClassifier.set("sources")
    from(sourceSets["main"].allSource)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = releaseProps.getProperty("ARTIFACT_ID")
            from(components["java"])
            artifact(tasks.named("sourcesJar"))
            pom {
                name.set("DexPatcher")
                description.set(
                    "dex 字节级增量编辑器：只改必须改的字节，其余原样拷贝。" +
                        "读用 dexlib2，写自己来（DexPatcher / PoolInjector / FastInjector）。"
                )
                licenses {
                    license {
                        name.set("Apache-2.0")
                    }
                }
            }
        }
    }
    repositories {
        // ── 两个发布目标，各自**按令牌是否存在**决定要不要加进来 ──
        //
        // 为什么用条件而不是都写上：`./gradlew publish` 会往**所有**已声明的仓库推。
        // 在 CNB 上没有 GitHub 的令牌 → 推到 github 必 401；
        // 反过来在 GitHub Actions 上没有 CNB_TOKEN → 推 cnb 必 401。
        // 都写死会让「哪个环境都能 publish」变成「哪个环境都 publish 失败」。
        if (providers.gradleProperty("cnbArtifactsGradlePassword").isPresent ||
            !System.getenv("CNB_TOKEN").isNullOrBlank()
        ) {
            maven {
                name = "cnbMavenLibs"
                url = uri("https://maven.cnb.cool/zzgs219/maven-libs/-/packages/")
                credentials {
                    username = "cnb"
                    password = (System.getenv("CNB_TOKEN")
                        ?: providers.gradleProperty("cnbArtifactsGradlePassword").orNull).orEmpty()
                }
            }
        }
        // GitHub Packages（同仓库 https://github.com/zzgs219G/DexPatcher）
        //
        // ⚠️ 与 CNB maven-libs 的差别：**读也要认证**（匿名 GET 401）。
        //    Maven/Gradle registry 是「仓库作用域」的，权限跟着仓库走。
        //    在 GitHub Actions 里用 GITHUB_TOKEN（workflow 要 permissions: packages: write）；
        //    本地/跨仓库读用 PAT classic（write:packages / read:packages）。
        val ghToken = System.getenv("GH_PACKAGES_TOKEN")
            ?: System.getenv("GITHUB_TOKEN")
            ?: providers.gradleProperty("gpr.key").orNull
        if (!ghToken.isNullOrBlank()) {
            maven {
                name = "githubPackages"
                url = uri("https://maven.pkg.github.com/zzgs219G/DexPatcher")
                credentials {
                    username = System.getenv("GITHUB_ACTOR")
                        ?: providers.gradleProperty("gpr.user").orNull
                        ?: "zzgs219G"
                    password = ghToken
                }
            }
        }
    }
}

// 中文测试方法名 → HTML 报告文件名里带中文，而 Gradle 按 JVM 的文件名编码
// （由 LANG 决定的 sun.jnu.encoding）写盘：容器里 LANG 为空（POSIX/ASCII）时
// 文件名里的中文变成 ????，随后哈希报告目录报 "No such file or directory"。
// sun.jnu.encoding 无法用 -D 覆盖（它来自 locale），故关掉 HTML 报告 ——
// XML 结果（build/test-results/test）里方法名是 UTF-8，够 CI 看。
tasks.withType<Test>().configureEach {
    reports.html.required = false
    systemProperty("file.encoding", "UTF-8")
    jvmArgs("-Dfile.encoding=UTF-8")
}
