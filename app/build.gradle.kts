plugins {
    id("com.android.application")
}

android {
    namespace = "cn.duoshelf"
    compileSdk = 36
    defaultConfig {
        applicationId = "cn.duoshelf"
        minSdk = 26
        targetSdk = 36
        versionCode = 10201
        versionName = "1.2.1"
        testInstrumentationRunner = "cn.duoshelf.DeviceChecks"
    }
    buildTypes {
        create("qa") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".qa"
            versionNameSuffix = "-qa"
        }
        getByName("debug") {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
        }
        getByName("release") {
            // The public APK is signed with apksigner after Gradle completes.
            isDebuggable = false
            isMinifyEnabled = false
            // Staging trees can have different HEADs. Compare the entire unsigned APK before signing.
            vcsInfo.include = false
        }
    }
    // The in-app picker works offline, even if an app bundle is used instead of the release APK.
    bundle {
        language { enableSplit = false }
    }
    testBuildType = "qa"
    sourceSets {
        getByName("test").kotlin.directories.add("src/sharedTest/kotlin")
        getByName("androidTest").kotlin.directories.add("src/sharedTest/kotlin")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.resources.excludes += setOf(
        "META-INF/versions/**", "META-INF/DEPENDENCIES", "META-INF/INDEX.LIST",
        "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA"
    )
}

dependencies {
    implementation("com.hierynomus:smbj:0.15.0")
    implementation("com.github.mwiede:jsch:2.28.10")
    implementation("commons-net:commons-net:3.13.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.rapid7.client:dcerpc:0.12.13") {
        exclude(group = "com.google.guava", module = "guava")
    }
    implementation("com.google.guava:guava:33.4.8-android")
    implementation("commons-io:commons-io:2.20.0")
    implementation("org.apache.commons:commons-lang3:3.19.0")
    implementation("net.lingala.zip4j:zip4j:2.12.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.tukaani:xz:1.13")
    implementation("io.github.realburst:unrar5j:v3.0.1")
    implementation("org.slf4j:slf4j-nop:2.0.18")
    val commonmark = "0.33.0"
    implementation("org.commonmark:commonmark:$commonmark")
    implementation("org.commonmark:commonmark-ext-gfm-tables:$commonmark")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:$commonmark")
    implementation("org.commonmark:commonmark-ext-task-list-items:$commonmark")
    testImplementation("junit:junit:4.13.2")
}
