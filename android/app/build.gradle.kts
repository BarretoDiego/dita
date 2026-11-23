import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Keystore fica FORA do repo. Caminho padrão: ~/.config/voice-keyboard/keystore.properties
// (storeFile, storePassword, keyAlias, keyPassword). Sem ele, usa a chave de debug.
val keystoreProps = Properties().apply {
    val path = System.getenv("VOICE_KEYBOARD_KEYSTORE_PROPS")
        ?: "${System.getProperty("user.home")}/.config/voice-keyboard/keystore.properties"
    val f = file(path)
    if (f.exists()) f.inputStream().use { load(it) }
}

// URL e token do relay embutidos no APK (zero configuração no celular).
// Arquivo FORA do repo: ~/.config/voice-keyboard/relay.properties (relayUrl, relayToken).
val relayProps = Properties().apply {
    val f = file(System.getenv("VOICE_KEYBOARD_RELAY_PROPS")
        ?: "${System.getProperty("user.home")}/.config/voice-keyboard/relay.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun quoted(v: String?) = "\"" + (v ?: "").replace("\\", "\\\\").replace("\"", "\\\"") + "\""

// Build pessoal do dono (`-Pdita.personal=true`): pode levar URL e token embutidos.
// Qualquer outro APK de release sai sem token e sem URL: a primeira abertura pede o QR do Dita Desktop.
val personalBuild = providers.gradleProperty("dita.personal").map { it.toBoolean() }.getOrElse(false)
val embeddedRelayUrl = relayProps.getProperty("relayUrl", "")
val embeddedRelayToken = relayProps.getProperty("relayToken", "")

android {
    namespace = "dev.barreto.voicekeyboard"
    compileSdk = 36

    testBuildType = if (providers.gradleProperty("dita.deviceTest").isPresent) "deviceTest" else "debug"

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        applicationId = "dev.barreto.voicekeyboard"
        minSdk = 31
        targetSdk = 36
        versionCode = 21
        versionName = "0.12.0"
        buildConfigField("boolean", "PERSONAL_CLIP_SYNC", personalBuild.toString())
        buildConfigField("String", "RELAY_URL", quoted(embeddedRelayUrl))
        buildConfigField("String", "RELAY_TOKEN", quoted(embeddedRelayToken))
    }

    signingConfigs {
        if (keystoreProps.containsKey("storeFile")) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            // Fora do build pessoal, o endereço do relay também não vai embutido (o token é barrado abaixo).
            if (!personalBuild) buildConfigField("String", "RELAY_URL", quoted(""))
        }
        if (providers.gradleProperty("dita.deviceTest").isPresent) {
            create("deviceTest") {
                initWith(getByName("release"))
                isMinifyEnabled = false
                isShrinkResources = false
                matchingFallbacks += "release"
            }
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
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.06.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("androidx.savedstate:savedstate-ktx:1.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.core:core-ktx:1.16.0")
    // Sugestões em linha do preenchimento automático (Bitwarden) na barra do teclado.
    implementation("androidx.autofill:autofill:1.3.0")
    // Recorte de fundo das figurinhas (no aparelho, via Google Play services).
    implementation("com.google.android.gms:play-services-mlkit-subject-segmentation:16.0.0-beta1")
    // Leitor de QR do pareamento (Google code scanner: sem permissão de câmera no app).
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // Ler texto de foto (atalho "Ler texto"): no aparelho, modelo baixado pelo Google Play services.
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// Release com token embutido só no build pessoal: sem a flag, o assembleRelease/bundleRelease falha.
val checkReleaseSecrets by tasks.registering {
    val tokenSet = embeddedRelayToken.isNotBlank()
    val personal = personalBuild
    doLast {
        if (tokenSet && !personal) {
            throw GradleException(
                "relayToken está definido em relay.properties e iria embutido no APK de release. " +
                    "Remova-o, aponte VOICE_KEYBOARD_RELAY_PROPS para um arquivo sem token, " +
                    "ou, para o seu APK pessoal, rode com -Pdita.personal=true.",
            )
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkReleaseSecrets) }
