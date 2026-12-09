plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.passarinhodetectionsystem2"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "com.example.passarinhodetectionsystem2"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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

    // pra nao comprimir o bin e o json do banco de dados e configs
    buildFeatures {
        viewBinding = true
    }
    androidResources {
        noCompress += listOf("bin", "json", "wav")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    testImplementation("org.json:json:20240303")
}