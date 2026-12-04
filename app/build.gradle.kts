import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jlleitschuh.gradle.ktlint")
    id("io.gitlab.arturbosch.detekt")
}

android {
    namespace = "com.carlink"
    compileSdk = 37

    val ownerApplicationId = "com.relay.drive"

    defaultConfig {
        applicationId = ownerApplicationId
        minSdk = 29
        targetSdk = 36
        val appVersionCode = 102
        versionCode = appVersionCode
        versionName = "%d.%02d".format(appVersionCode / 100, appVersionCode % 100)

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    // Release signing: reads local gitignored key.properties first (for fast Android Studio
    // sideloadRelease builds), then falls back to CI environment variables.
    val keyPropsFile = rootProject.file("key.properties")
    val keyProps =
        Properties().apply {
            if (keyPropsFile.exists()) {
                keyPropsFile.inputStream().use { load(it) }
            }
        }
    val releaseKeystorePath: String? =
        keyProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
            ?: System.getenv("CARLINK_KEYSTORE_FILE")
    val hasReleaseSigning = releaseKeystorePath != null && file(releaseKeystorePath).exists()

    signingConfigs {
        create("release") {
            if (hasReleaseSigning) {
                storeFile = file(requireNotNull(releaseKeystorePath))
                storePassword =
                    keyProps.getProperty("storePassword")
                        ?: System.getenv("CARLINK_KEYSTORE_PASSWORD")
                keyAlias =
                    keyProps.getProperty("keyAlias")
                        ?: System.getenv("CARLINK_KEY_ALIAS")
                keyPassword =
                    keyProps.getProperty("keyPassword")
                        ?: System.getenv("CARLINK_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    flavorDimensions += "distribution"

    productFlavors {
        create("sideload") {
            dimension = "distribution"
        }
        create("play") {
            dimension = "distribution"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { test ->
                test.jvmArgs(
                    "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                    "--add-opens=java.base/java.io=ALL-UNNAMED",
                    "--add-opens=java.base/java.lang=ALL-UNNAMED",
                    "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
                )
            }
        }
    }

    lint {
        disable += "DiscouragedApi"
        baseline = file("lint-baseline.xml")
    }
}

androidComponents {
    beforeVariants(selector().withName("playDebug")) { variant ->
        variant.enable = false
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        freeCompilerArgs.addAll("-opt-in=kotlin.RequiresOptIn")
        allWarningsAsErrors.set(false)
    }
}

ktlint {
    android.set(true)
    outputToConsole.set(true)
    ignoreFailures.set(true)
}

detekt {
    buildUponDefaultConfig = true
    allRules = false
    file("$rootDir/detekt.yml").takeIf { it.exists() }?.let { config.setFrom(it) }
    file("$rootDir/detekt-baseline.xml").takeIf { it.exists() }?.let { baseline = it }
    ignoreFailures = true
}

dependencies {
    // Kotlin
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // AndroidX Core & Lifecycle
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.activity:activity-compose:1.13.0")

    // Compose BOM (core icons only — custom RelayIcons replaces 30MB material-icons-extended)
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.09.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
