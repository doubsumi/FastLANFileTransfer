plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Output APK is named after the product: Qingzhou-<variant>.apk
base {
    archivesName.set("Qingzhou")
}

android {
    namespace = "com.fastlan.qingzhou"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.fastlan.qingzhou"
        minSdk = 29
        targetSdk = 37
        versionCode = 8
        versionName = "0.1.7"
    }

    buildTypes {
        // Beta 测试包：与 release 相同的资源处理，使用 debug 签名便于直接安装，版本名追加 -beta。
        create("beta") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = true
            versionNameSuffix = "-beta"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    implementation(project(":backend"))

    val composeBom = platform("androidx.compose:compose-bom:2025.01.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
