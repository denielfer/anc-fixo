import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "br.ancfixo"
    compileSdk = 36

    defaultConfig {
        applicationId = "br.ancfixo"
        minSdk = 26
        targetSdk = 36
        // Base em gradle.properties; o workflow de versão passa -PversaoCodigo/-PversaoNome com os da release.
        versionCode = providers.gradleProperty("versaoCodigo").get().toInt()
        versionName = providers.gradleProperty("versaoNome").get()
    }

    // Chave fixa de release (a mesma do workflow, via secrets): o APK novo instala por cima do antigo.
    // Sem ela, o release é assinado com a chave de debug da máquina, como antes.
    val chave = providers.environmentVariable("ANCFIXO_KEYSTORE").orNull
    val senhaDaChave = providers.environmentVariable("ANCFIXO_KEYSTORE_SENHA").orNull
    if (chave != null) {
        signingConfigs.create("fixa") {
            storeFile = file(chave)
            storePassword = senhaDaChave
            keyAlias = "ancfixo"
            keyPassword = senhaDaChave
        }
    }

    buildTypes {
        release {
            // R8: o APK cai de ~8 MB para ~1-2 MB e o Compose roda otimizado.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName(if (chave != null) "fixa" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
