extension {
    name = "extensions/waze/audio-apps.mpe"
}

android {
    namespace = "io.github.forsigh.waze.extension.audioapps"

    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
