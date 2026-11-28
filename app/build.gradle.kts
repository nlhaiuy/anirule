plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "app.rulegen"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.rulegen"
        minSdk = 26
        targetSdk = 34
        // CI 用构建序号作版本号，应用内更新靠它判断新旧
        val build = System.getenv("GITHUB_RUN_NUMBER")?.toInt() ?: 1
        versionCode = build
        versionName = "0.1.$build"
    }
    // 覆盖安装要求每次签名一致。CI 从仓库 Secrets 取固定密钥；没有时用默认调试密钥。
    System.getenv("SIGNING_KEYSTORE_FILE")?.let { path ->
        signingConfigs.getByName("debug") {
            storeFile = file(path)
            storePassword = System.getenv("SIGNING_PASSWORD")
            keyAlias = "anirule"
            keyPassword = System.getenv("SIGNING_PASSWORD")
        }
    }
    buildFeatures { aidl = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/capture-assets"))
}

// 注入脚本只维护一份（../capture/capture.js），构建时复制进 assets
val copyCapture by tasks.registering(Copy::class) {
    from("../capture/capture.js")
    into(layout.buildDirectory.dir("generated/capture-assets"))
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(copyCapture) }

dependencies {
    implementation(project(":core"))
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}
