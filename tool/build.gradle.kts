plugins {
    alias(libs.plugins.android.library)
}

fun getPropertyOrEnv(propertyName: String, envName: String = propertyName): String? {
    return if (project.hasProperty(propertyName)) {
        project.property(propertyName) as String
    } else {
        System.getenv(envName)
    }
}

fun getConfigValue(propertyName: String, default: String): String =
    getPropertyOrEnv(propertyName)?.takeIf { it.isNotBlank() } ?: default

// Mirrors the app module: the tool library needs the same endpoints for the
// default management URL and the debug bundle uploader.
val cloinkServerUrl = getConfigValue("CLOINK_SERVER_URL", "https://cloink.4w.ink")
val cloinkReleaseApiUrl = getConfigValue(
    "CLOINK_RELEASE_API_URL",
    "https://one.4w.ink/api/version-releases/public"
)
val cloinkDebugUploadUrl = getConfigValue("CLOINK_DEBUG_UPLOAD_URL", "")

android {

    namespace = "io.netbird.client.tool"
    compileSdk = rootProject.extra["compileSdkVersion"] as Int

    defaultConfig {
        minSdk = rootProject.extra["minSdkVersion"] as Int
        targetSdk = rootProject.extra["targetSdkVersion"] as Int

        buildConfigField("String", "CLOINK_SERVER_URL", "\"$cloinkServerUrl\"")
        buildConfigField("String", "CLOINK_RELEASE_API_URL", "\"$cloinkReleaseApiUrl\"")
        buildConfigField("String", "CLOINK_DEBUG_UPLOAD_URL", "\"$cloinkDebugUploadUrl\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }


    buildTypes {
        release {
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        buildConfig = true
    }
}


dependencies {
    implementation(project(":gomobile"))
    implementation(libs.appcompat)
    implementation(libs.material)
    implementation(libs.work.runtime)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    androidTestImplementation(libs.ext.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.work.testing)
}